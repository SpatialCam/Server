"""평가 세트를 서버에 던져 hit@3·MRR@10·정답 없음 판정·지연을 잰다(rag_design 13.2, 6-4 T1·T2·T3·T4).

    python3 eval/rag/run_eval.py --split dev                     # 운영과 같은 검색(절제 없음) 한 열
    python3 eval/rag/run_eval.py --split test --columns table    # 절제 표: text → +frame → +person → +filters → full

서버는 spatialcam.rag.eval-mode=true 여야 한다(질의마다 referenceTime 을 보내고, 절제 열은 요청의 ablation 필드로 고른다 —
운영 서버는 둘 다 400). 평가 전용 사용자로 로그인한다(evalclient.py — 환경 변수·파일·입력).

결과: --out 폴더(기본 eval/rag/results/<시각>/, git 제외)에 열마다 <열>.csv(질의별), summary.md(표), summary.json.
지표:
- hit@3 = 정답 episode_key 중 하나라도 상위 3 안(SRS 4.6 "Top-3 포함 확률"), MRR@10 = 첫 정답 순위의 역수(10 밖이면 0).
  정답이 있는 질의만 센다. 서버가 noMatch 로 답하거나 실패하면 그 질의는 놓친 것.
- 정답 없음 정확도 = no_match 질의 중 서버가 noMatch 로 답한 비율, 잘못된 정답 없음 = 정답이 있는 질의 중 noMatch 비율.
- 지연 = 클라이언트가 잰 요청 왕복(ms), 순차 실행의 p50/p95(nearest-rank). 동시 부하는 k6(S4).
라벨이 아직 없는(no_match 가 아닌데 relevant 가 빈) 질의는 지표에서 빼고 개수만 보고한다.
"""

from __future__ import annotations

import argparse
import csv
import json
import math
import sys
from datetime import datetime
from pathlib import Path

import yaml

sys.path.insert(0, str(Path(__file__).resolve().parent))
from check_queries import CATEGORIES, check, parse_reference_time  # noqa: E402
import evalclient  # noqa: E402

# 절제 표의 열(rag_design 13.2). None = 절제 없음(운영 동작 그대로 — 요청에 ablation 을 싣지 않는다)
COLUMNS: dict[str, dict | None] = {
    "text": {"signals": ["text"], "filters": False, "relaxedThreshold": False},
    "frame": {"signals": ["text", "frame"], "filters": False, "relaxedThreshold": False},
    "person": {"signals": ["text", "frame", "person"], "filters": False, "relaxedThreshold": False},
    "filters": {"signals": ["text", "frame", "person"], "filters": True, "relaxedThreshold": False},
    "full": None,
}
TABLE = list(COLUMNS)
FIELDS = ["id", "split", "category", "status", "no_match_response", "rank", "hit3", "rr10", "latency_ms",
          "top_episode_keys", "top1_matched_by", "interp_from", "interp_to", "interp_hours", "interp_people",
          "interp_text", "top_cosines", "signals"]


def percentile(values: list[float], q: float) -> float | None:
    if not values:
        return None
    ordered = sorted(values)
    return ordered[max(0, math.ceil(q * len(ordered)) - 1)]


def reference(q: dict) -> str:
    value = parse_reference_time(q["reference_time"])
    return value.isoformat()


def run_query(client: evalclient.Client, q: dict, ablation: dict | None) -> dict:
    body = {"query": q["query"], "referenceTime": reference(q)}
    if ablation is not None:
        body["ablation"] = ablation
    status, res, ms = client.post_timed("/api/search", body)
    row = {"id": q["id"], "split": q["split"], "category": q["category"], "status": status,
           "latency_ms": round(ms, 1)}
    items = (res or {}).get("items") or []
    keys = [i.get("episodeKey") for i in items]
    relevant = set(q["relevant"])
    rank = next((n for n, k in enumerate(keys, 1) if k in relevant), None) if status == 200 else None
    interpreted = (res or {}).get("interpreted") or {}
    row.update({
        "no_match_response": (res or {}).get("noMatch") if status == 200 else None,
        "rank": rank,
        "hit3": int(rank is not None and rank <= 3),
        "rr10": round(1 / rank, 4) if rank is not None and rank <= 10 else 0,
        "top_episode_keys": "|".join(k for k in keys if k),
        "top1_matched_by": "+".join(items[0].get("matchedBy") or []) if items else "",
        "interp_from": interpreted.get("from"),
        "interp_to": interpreted.get("to"),
        "interp_hours": json.dumps(interpreted.get("hours")) if interpreted.get("hours") is not None else "",
        "interp_people": "|".join(interpreted.get("people") or []),
        "interp_text": interpreted.get("text"),
        # 평가 모드 응답의 debug.topCosines(임계 판정 전 1위의 신호별 cosine) — calibrate.py 의 입력.
        # 빈칸 = 임계가 적용되지 않은 질의(필터만 등), {} = 의미 검색 후보 없음
        "top_cosines": top_cosines(res),
        # debug.signals: 실제로 물은 신호(JSON 배열). CLIP 이 실패·지연되면 ["text"] — calibrate 가 그런 질의를 거부한다
        "signals": debug_signals(res),
    })
    return row


def top_cosines(res: dict | None) -> str:
    debug = (res or {}).get("debug")
    if not debug or debug.get("topCosines") is None:
        return ""
    return json.dumps(debug["topCosines"], sort_keys=True)


def debug_signals(res: dict | None) -> str:
    debug = (res or {}).get("debug")
    if not debug or debug.get("signals") is None:
        return ""
    return json.dumps(debug["signals"])


def summarize(rows: list[dict], queries: dict[str, dict]) -> dict:
    answerable = [r for r in rows if queries[r["id"]]["category"] != "no_match" and queries[r["id"]]["relevant"]]
    no_match = [r for r in rows if queries[r["id"]]["category"] == "no_match"]
    unlabeled = [r["id"] for r in rows if queries[r["id"]]["category"] != "no_match" and not queries[r["id"]]["relevant"]]
    ok = [r["latency_ms"] for r in rows if r["status"] == 200]

    def ratio(part, whole):
        return round(part / len(whole), 4) if whole else None

    by_category = {}
    for c in CATEGORIES:
        if c == "no_match":
            continue
        rs = [r for r in answerable if r["category"] == c]
        if rs:
            by_category[c] = {"n": len(rs), "hit3": ratio(sum(r["hit3"] for r in rs), rs),
                              "mrr10": ratio(sum(r["rr10"] for r in rs), rs)}
    return {
        "queries": len(rows),
        "answerable": len(answerable),
        "hit3": ratio(sum(r["hit3"] for r in answerable), answerable),
        "mrr10": ratio(sum(r["rr10"] for r in answerable), answerable),
        "no_match_queries": len(no_match),
        "no_match_accuracy": ratio(sum(1 for r in no_match if r["no_match_response"] is True), no_match),
        "false_no_match": ratio(sum(1 for r in answerable if r["no_match_response"] is True), answerable),
        "failed": [r["id"] for r in rows if r["status"] != 200],
        "unlabeled": unlabeled,
        "latency_p50_ms": percentile(ok, 0.5),
        "latency_p95_ms": percentile(ok, 0.95),
        "by_category": by_category,
    }


def fmt(v) -> str:
    """비율(0–1): 소수 셋째 자리, 없으면 –."""
    return "–" if v is None else f"{v:.3f}"


def fmt_ms(v) -> str:
    return "–" if v is None else f"{v:.0f}"


def markdown(split: str, summaries: dict[str, dict]) -> str:
    lines = [f"# RAG 평가 결과 — split={split}, {datetime.now().astimezone().isoformat(timespec='seconds')}", "",
             "| 열 | 질의 | 정답 있음 | hit@3 | MRR@10 | 정답 없음 정확도 | 잘못된 정답 없음 | p50 ms | p95 ms | 실패 |",
             "|---|---|---|---|---|---|---|---|---|---|"]
    for name, s in summaries.items():
        lines.append(f"| {name} | {s['queries']} | {s['answerable']} | {fmt(s['hit3'])} | {fmt(s['mrr10'])} | "
                     f"{fmt(s['no_match_accuracy'])} | {fmt(s['false_no_match'])} | {fmt_ms(s['latency_p50_ms'])} | "
                     f"{fmt_ms(s['latency_p95_ms'])} | {len(s['failed'])} |")
    for name, s in summaries.items():
        if not s["by_category"]:
            continue
        lines += ["", f"## 범주별 — {name}", "", "| 범주 | n | hit@3 | MRR@10 |", "|---|---|---|---|"]
        lines += [f"| {c} | {v['n']} | {fmt(v['hit3'])} | {fmt(v['mrr10'])} |" for c, v in s["by_category"].items()]
    any_summary = next(iter(summaries.values()))
    if any_summary["unlabeled"]:
        lines += ["", f"라벨 없음(지표 제외) {len(any_summary['unlabeled'])}문: {', '.join(any_summary['unlabeled'])}"]
    return "\n".join(lines) + "\n"


def main() -> int:
    ap = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    evalclient.add_connection_args(ap)
    ap.add_argument("--queries", type=Path, default=Path(__file__).with_name("queries.yaml"))
    ap.add_argument("--split", choices=("dev", "test", "all"), required=True,
                    help="dev 로만 조정, test 로만 보고(README)")
    ap.add_argument("--columns", default="full",
                    help=f"쉼표로 구분한 열({', '.join(COLUMNS)}) 또는 table(전부, 이 순서). 기본 full")
    ap.add_argument("--warmup", type=int, default=3, help="기록하지 않는 첫 요청 수(JIT·연결), 기본 %(default)s")
    ap.add_argument("--out", type=Path, help="결과 폴더(기본 eval/rag/results/<시각>)")
    args = ap.parse_args()

    columns = TABLE if args.columns == "table" else [c.strip() for c in args.columns.split(",") if c.strip()]
    unknown = [c for c in columns if c not in COLUMNS]
    if unknown or not columns:
        ap.error(f"unknown columns {unknown}; choose from {list(COLUMNS)} or table")

    errors, queries = check(yaml.safe_load(args.queries.read_text(encoding="utf-8")))
    if errors:
        print("\n".join(f"ERROR {e}" for e in errors) + "\nrun check_queries.py first", file=sys.stderr)
        return 1
    selected = [q for q in queries if args.split == "all" or q["split"] == args.split]
    missing = [q["id"] for q in selected if q["reference_time"] is None]
    if missing:
        print(f"ERROR reference_time missing (the server needs it to resolve relative dates): {', '.join(missing)}",
              file=sys.stderr)
        return 1
    if not selected:
        print(f"ERROR no queries in split {args.split}", file=sys.stderr)
        return 1

    out = args.out or Path(__file__).with_name("results") / datetime.now().strftime("%Y%m%d-%H%M%S")
    out.mkdir(parents=True, exist_ok=True)
    client = evalclient.connect(args)
    for _ in range(args.warmup):
        run_query(client, selected[0], None)

    by_id = {q["id"]: q for q in queries}
    summaries = {}
    for name in columns:
        rows = []
        for q in selected:
            row = run_query(client, q, COLUMNS[name])
            if row["status"] == 400:
                print(f"ERROR {q['id']}: HTTP 400 — is the server in evaluation mode (spatialcam.rag.eval-mode=true)?",
                      file=sys.stderr)
                return 1
            if row["status"] == 401:   # 토큰 만료·서버 재시작(키 재생성) — 이후 질의가 전부 실패로 기록되기 전에 멈춘다
                print(f"ERROR {q['id']}: HTTP 401 — the login expired or the server restarted; run again",
                      file=sys.stderr)
                return 1
            rows.append(row)
        with (out / f"{name}.csv").open("w", newline="", encoding="utf-8") as f:
            writer = csv.DictWriter(f, fieldnames=FIELDS, extrasaction="ignore")
            writer.writeheader()
            writer.writerows(rows)
        summaries[name] = summarize(rows, by_id)
        s = summaries[name]
        print(f"{name}: hit@3={fmt(s['hit3'])} MRR@10={fmt(s['mrr10'])} no_match_acc={fmt(s['no_match_accuracy'])} "
              f"p95={fmt_ms(s['latency_p95_ms'])}ms failed={len(s['failed'])}")

    (out / "summary.json").write_text(json.dumps({"split": args.split, "columns": summaries}, ensure_ascii=False,
                                                 indent=2), encoding="utf-8")
    (out / "summary.md").write_text(markdown(args.split, summaries), encoding="utf-8")
    print(f"results: {out}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
