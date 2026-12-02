"""정답 없음 임계 τ/τ′ 보정(rag_design 8.3, 6-4 T2·S6): dev 세트를 임계 없이 한 번 돌린 결과로 임계 격자를 오프라인 대입한다.

    python3 eval/rag/run_eval.py --split dev --out eval/rag/results/dev-cal     # 서버 임계는 기본(-1 = 모두 통과)
    python3 eval/rag/calibrate.py eval/rag/results/dev-cal                       # → calibration.md, frontier.csv

서버 판정과 같은 식을 쓴다(SearchThresholds): 의미 검색 1위의 신호별 cosine 중 **하나라도** 그 신호의 임계 이상이면 표시, 아니면 noMatch.
시간·사람 조건이 있는 질의(interpreted 의 from/hours/people 중 하나)는 완화 임계 τ′, 없으면 τ. 필터만 질의는 임계가 없다.
입력 cosine 은 평가 모드 응답의 debug.topCosines(임계 판정 전 값) — run_eval 이 CSV 의 top_cosines 열에 남긴다.

입력은 full 열(full.csv)만이다 — 운영 임계를 정하는 것이므로 운영과 같은 검색이어야 한다. 절제 열은 판정 조건이 다르다
(filters 열은 τ′ 를 끈 채 항상 τ, text·frame·person 열은 필터를 꺼 조건이 없다).
입력 검사(하나라도 걸리면 거부 — 보정 결과가 조용히 틀어지는 것을 막는다):
- split 이 dev 가 아님(--allow-split 로 무시), summary.json 에 실패한 질의가 있음(재실행).
- 서버 임계가 켜진 채 돌림(1위가 있는데 noMatch).
- CLIP degrade: 의미 검색 질의의 debug.signals 가 text·frame·person 전부가 아님 — 이미지 신호 없이 잰 cosine 이 섞이면
  frame·person 임계가 실제보다 느슨하게 나온다. 임베딩 서비스를 안정시키고 재실행.

고르는 규칙: hit@3 손실(임계 없음 대비, 정답 있는 질의 전체 기준)이 --max-loss(기본 3%p) 이하인 τ·τ′ 조합 중
정답 없음 정확도가 가장 높은 것 → 같으면 잘못된 정답 없음이 적은 것 → 같으면 임계가 낮은(덜 엄격한) 것.
τ 와 τ′ 는 손실 예산을 나눠 쓰도록 함께 고른다(따로 고르면 합친 손실이 예산을 넘을 수 있다).
후보 임계: 판정은 관측된 cosine 값 사이에서만 바뀐다. 이웃한 두 관측값 (a, b] 사이의 임계는 모두 같은 판정이므로 구간마다 하나,
**구간의 중점**(넷째 자리 반올림 — 구간 밖으로 나가면 반올림하지 않은 값)을 후보로 쓴다. 가장 엄격한 끝(b)을 고르면 dev 에서
겨우 통과한 정답이 test 에서는 살짝 낮게 나와 떨어지기 쉽다. 여기에 최댓값과 1 사이의 중점("그 신호로는 통과 없음"),
−1(그 신호 끔 — 최솟값 아래 구간과 같은 판정)을 더한다.

dev 로만 보정한다(README "dev 로만 조정, test 로만 보고") — 다른 split 의 결과면 거부한다(--allow-split 로 무시).
"""

from __future__ import annotations

import argparse
import csv
import itertools
import json
import math
import sys
from pathlib import Path

import yaml

sys.path.insert(0, str(Path(__file__).resolve().parent))
from check_queries import check  # noqa: E402

SIGNALS = ("text", "frame", "person")
OFF = -1.0
COLUMN = "full"


def between(lo: float, hi: float) -> float:
    """lo < t <= hi 인 임계 하나 — 중점을 넷째 자리로 반올림, 구간 밖으로 나가면 반올림하지 않은 중점(그래도 안 되면 hi)."""
    mid = (lo + hi) / 2
    short = round(mid, 4)
    if lo < short <= hi:
        return short
    return mid if lo < mid <= hi else hi


def candidates(values: list[float]) -> list[float]:
    seen = sorted(set(values))
    out = {OFF}
    out.update(between(lo, hi) for lo, hi in zip(seen, seen[1:]))
    if seen and seen[-1] < 1.0:
        out.add(between(seen[-1], 1.0))
    return sorted(out)


def fmt_tau(t: float) -> str:
    """properties 에 쓸 값 — 짧게 쓰되 다시 읽었을 때 같은 double 이 되게."""
    short = f"{t:g}"
    return short if float(short) == t else repr(t)


def passes(top: dict[str, float], tau: tuple[float, float, float]) -> bool:
    return any(top[s] >= t for s, t in zip(SIGNALS, tau) if s in top)


def relaxed(row: dict) -> bool:
    return bool(row["interp_from"] or row["interp_hours"] or row["interp_people"])


def load(results: Path, queries_path: Path, allow_split: bool) -> list[dict]:
    summary = json.loads((results / "summary.json").read_text(encoding="utf-8"))
    if summary.get("split") != "dev" and not allow_split:
        raise SystemExit(f"results are split={summary.get('split')}: calibrate on dev only (or --allow-split)")
    column = (summary.get("columns") or {}).get(COLUMN)
    if column is None:
        raise SystemExit(f"no {COLUMN} column in the results — run run_eval.py with --columns {COLUMN} (the default)")
    if column.get("failed"):
        raise SystemExit(f"{len(column['failed'])} queries failed ({', '.join(column['failed'])}): run the dev set again")
    errors, queries = check(yaml.safe_load(queries_path.read_text(encoding="utf-8")))
    if errors:
        raise SystemExit("queries.yaml is invalid — run check_queries.py")
    by_id = {q["id"]: q for q in queries}
    rows = []
    with (results / f"{COLUMN}.csv").open(encoding="utf-8") as f:
        reader = csv.DictReader(f)
        if "signals" not in (reader.fieldnames or []):
            raise SystemExit("no signals column in the results — run them again with the current run_eval.py")
        for row in reader:
            q = by_id.get(row["id"])
            if q is None:
                raise SystemExit(f"{row['id']} is not in {queries_path}")
            row["answerable"] = q["category"] != "no_match" and bool(q["relevant"])
            row["no_match"] = q["category"] == "no_match"
            row["hit3"] = int(row["hit3"])
            row["top"] = json.loads(row["top_cosines"]) if row["top_cosines"] else None
            row["queried"] = json.loads(row["signals"]) if row["signals"] else None
            rows.append(row)
    if not any(r["top"] for r in rows):
        raise SystemExit("no top_cosines in the results — run run_eval.py against a server in evaluation mode")
    stale = [r["id"] for r in rows if r["top"] and r["no_match_response"] == "True"]
    if stale:
        raise SystemExit("the server answered no match although it had a top result "
                         f"({', '.join(stale)}): run the dev set with thresholds off (-1, the default)")
    # 사람 조건에 맞는 이벤트가 없어 아무것도 묻지 않은 질의는 [] — 그 외 의미 검색은 세 신호를 모두 물었어야 한다
    degraded = [r["id"] for r in rows if r["top"] is not None and r["queried"] and r["queried"] != list(SIGNALS)]
    if degraded:
        raise SystemExit(f"image signals were not queried for {', '.join(degraded)} (CLIP failed or was slow): "
                         "check the embedding service and run the dev set again")
    return rows


def frontier(rows: list[dict]) -> dict[int, tuple]:
    """한 묶음(τ 또는 τ′ 대상 질의)에서 손실 k(놓치게 되는 hit 수)마다 가장 좋은 (정답 없음 맞춘 수, -잘못된 정답 없음, -임계 합, 임계)."""
    semantic = [r for r in rows if r["top"]]
    candidates_by_signal = []
    for s in SIGNALS:
        candidates_by_signal.append(candidates([r["top"][s] for r in semantic if s in r["top"]]))
    best: dict[int, tuple] = {}
    for tau in itertools.product(*candidates_by_signal):
        loss = nm_ok = false_nm = 0
        for r in semantic:
            ok = passes(r["top"], tau)
            if r["answerable"]:
                loss += r["hit3"] and not ok
                false_nm += not ok
            elif r["no_match"]:
                nm_ok += not ok
        key = (nm_ok, -false_nm, -sum(tau), tau)
        if loss not in best or key > best[loss]:
            best[loss] = key
    return best


def pick(strict: dict[int, tuple], relax: dict[int, tuple], budget: int):
    best = None
    for ks, vs in strict.items():
        for kr, vr in relax.items():
            if ks + kr > budget:
                continue
            key = (vs[0] + vr[0], vs[1] + vr[1], vs[2] + vr[2])
            if best is None or key > best[0]:
                best = (key, vs[3], vr[3])
    return best[1], best[2]


def metrics(rows: list[dict], tau, tau_relaxed) -> dict:
    answerable = [r for r in rows if r["answerable"]]
    no_match = [r for r in rows if r["no_match"]]

    def shown(r):
        if r["top"] is None:                       # 임계 미적용(필터만 등) — 서버가 낸 그대로
            return r["no_match_response"] != "True"
        if not r["top"]:                           # 의미 검색 후보 없음
            return False
        return passes(r["top"], tau_relaxed if relaxed(r) else tau)

    def ratio(n, d):
        return round(n / len(d), 4) if d else None

    return {"hit3": ratio(sum(r["hit3"] for r in answerable if shown(r)), answerable),
            "no_match_accuracy": ratio(sum(1 for r in no_match if not shown(r)), no_match),
            "false_no_match": ratio(sum(1 for r in answerable if not shown(r)), answerable)}


def props(prefix: str, tau) -> list[str]:
    return [f"spatialcam.rag.threshold.{prefix}{s}={fmt_tau(t)}" for s, t in zip(SIGNALS, tau)]


def main() -> int:
    ap = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    ap.add_argument("results", type=Path, help="run_eval.py 결과 폴더(dev, 임계 없이)")
    ap.add_argument("--queries", type=Path, default=Path(__file__).with_name("queries.yaml"))
    ap.add_argument("--max-loss", type=float, default=0.03, help="허용하는 hit@3 손실(비율, 기본 %(default)s = 3%%p)")
    ap.add_argument("--allow-split", action="store_true", help="dev 가 아닌 결과로도 계산(보고용 보정에는 쓰지 말 것)")
    args = ap.parse_args()

    rows = load(args.results, args.queries, args.allow_split)
    answerable = sum(1 for r in rows if r["answerable"])
    if not answerable:
        raise SystemExit("no labelled answerable query in the results")
    budget = math.floor(args.max_loss * answerable + 1e-9)
    strict_rows = [r for r in rows if not relaxed(r)]
    relaxed_rows = [r for r in rows if relaxed(r)]
    strict, relax = frontier(strict_rows), frontier(relaxed_rows)
    tau, tau_relaxed = pick(strict, relax, budget)
    before = metrics(rows, (OFF,) * 3, (OFF,) * 3)
    after = metrics(rows, tau, tau_relaxed)

    with (args.results / "frontier.csv").open("w", newline="", encoding="utf-8") as f:
        w = csv.writer(f)
        w.writerow(["group", "lost_hits", "no_match_correct", "false_no_match", *SIGNALS])
        for name, front in (("strict", strict), ("relaxed", relax)):
            best_so_far = -1
            for k in sorted(front):                # 손실을 더 내고도 나아지지 않는 점은 곡선에서 뺀다(Pareto)
                nm_ok, neg_false, _, t = front[k]
                if nm_ok > best_so_far:
                    best_so_far = nm_ok
                    w.writerow([name, k, nm_ok, -neg_false, *t])

    lines = [f"# 임계 보정 — {args.results} ({COLUMN}.csv)", "",
             f"정답 있는 질의 {answerable}문, 허용 손실 {args.max_loss:.0%}p → hit 최대 {budget}개까지 잃음. "
             f"τ 대상 {len(strict_rows)}문 · τ′ 대상 {len(relaxed_rows)}문(시간·사람 조건).", "",
             "| | hit@3 | 정답 없음 정확도 | 잘못된 정답 없음 |", "|---|---|---|---|",
             f"| 임계 없음 | {before['hit3']} | {before['no_match_accuracy']} | {before['false_no_match']} |",
             f"| 보정 후 | {after['hit3']} | {after['no_match_accuracy']} | {after['false_no_match']} |", "",
             "application.properties (−1 = 그 신호로는 항상 통과):", "", "```properties",
             *props("", tau), *props("relaxed.", tau_relaxed), "```", "",
             "손실별 최선(곡선): frontier.csv — group, 잃는 hit 수, 맞춘 정답 없음 수, 잘못된 정답 없음 수, 임계."]
    for name, t in (("τ", tau), ("τ′", tau_relaxed)):
        if any(v == OFF for v in t) and any(v != OFF for v in t):
            lines += ["", f"주의: {name} 에 −1 과 값이 섞였다 — −1 인 신호가 1위에 나오면 항상 통과한다(서버가 기동 시 WARN)."]
    (args.results / "calibration.md").write_text("\n".join(lines) + "\n", encoding="utf-8")
    print("\n".join(lines[4:8]))
    print("\n".join(props("", tau) + props("relaxed.", tau_relaxed)))
    print(f"-> {args.results / 'calibration.md'}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
