"""정답 없음 임계 τ/τ′ 보정(rag_design 8.3, 6-4 T2·S6): dev 세트를 임계 없이 한 번 돌린 결과로 임계 격자를 오프라인 대입한다.

    python3 eval/rag/run_eval.py --split dev --out eval/rag/results/dev-cal     # 서버 임계는 기본(-1 = 모두 통과)
    python3 eval/rag/calibrate.py eval/rag/results/dev-cal                       # → calibration.md, frontier.csv

서버 판정과 같은 식을 쓴다(SearchThresholds): 의미 검색 1위의 신호별 cosine 중 **하나라도** 그 신호의 임계 이상이면 표시, 아니면 noMatch.
시간·사람 조건이 있는 질의(interpreted 의 from/hours/people 중 하나)는 완화 임계 τ′, 없으면 τ. 필터만 질의는 임계가 없다.
입력 cosine 은 평가 모드 응답의 debug.topCosines(임계 판정 전 값) — run_eval 이 CSV 의 top_cosines 열에 남긴다.

고르는 규칙: hit@3 손실(임계 없음 대비, 정답 있는 질의 전체 기준)이 --max-loss(기본 3%p) 이하인 τ·τ′ 조합 중
정답 없음 정확도가 가장 높은 것 → 같으면 잘못된 정답 없음이 적은 것 → 같으면 임계가 낮은(덜 엄격한) 것.
τ 와 τ′ 는 손실 예산을 나눠 쓰도록 함께 고른다(따로 고르면 합친 손실이 예산을 넘을 수 있다).
후보 임계는 dev 에서 관측된 cosine 값(넷째 자리 내림)과 −1(그 신호 끔) — 판정이 바뀌는 지점은 그 값들뿐이다.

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


def floor4(v: float) -> float:
    return math.floor(v * 10_000) / 10_000


def passes(top: dict[str, float], tau: tuple[float, float, float]) -> bool:
    return any(top[s] >= t for s, t in zip(SIGNALS, tau) if s in top)


def relaxed(row: dict) -> bool:
    return bool(row["interp_from"] or row["interp_hours"] or row["interp_people"])


def load(results: Path, column: str, queries_path: Path, allow_split: bool) -> list[dict]:
    summary = json.loads((results / "summary.json").read_text(encoding="utf-8"))
    if summary.get("split") != "dev" and not allow_split:
        raise SystemExit(f"results are split={summary.get('split')}: calibrate on dev only (or --allow-split)")
    errors, queries = check(yaml.safe_load(queries_path.read_text(encoding="utf-8")))
    if errors:
        raise SystemExit("queries.yaml is invalid — run check_queries.py")
    by_id = {q["id"]: q for q in queries}
    rows = []
    with (results / f"{column}.csv").open(encoding="utf-8") as f:
        for row in csv.DictReader(f):
            q = by_id.get(row["id"])
            if q is None:
                raise SystemExit(f"{row['id']} is not in {queries_path}")
            row["answerable"] = q["category"] != "no_match" and bool(q["relevant"])
            row["no_match"] = q["category"] == "no_match"
            row["hit3"] = int(row["hit3"])
            row["top"] = json.loads(row["top_cosines"]) if row["top_cosines"] else None
            rows.append(row)
    if not any(r["top"] for r in rows):
        raise SystemExit("no top_cosines in the results — run run_eval.py against a server in evaluation mode")
    stale = [r["id"] for r in rows if r["top"] and r["no_match_response"] == "True"]
    if stale:
        raise SystemExit("the server answered no match although it had a top result "
                         f"({', '.join(stale)}): run the dev set with thresholds off (-1, the default)")
    return rows


def frontier(rows: list[dict]) -> dict[int, tuple]:
    """한 묶음(τ 또는 τ′ 대상 질의)에서 손실 k(놓치게 되는 hit 수)마다 가장 좋은 (정답 없음 맞춘 수, -잘못된 정답 없음, -임계 합, 임계)."""
    semantic = [r for r in rows if r["top"]]
    candidates = []
    for s in SIGNALS:
        seen = {floor4(r["top"][s]) for r in semantic if s in r["top"]}
        # 관측값 v 를 임계로 쓰면 v 이상이 통과(포함). (v_i, v_i+1] 사이 임계는 v_i+1 과 같은 판정이라 관측값이면 충분하고,
        # 최댓값 바로 위(+0.0001, 상한 1)를 더해 "이 신호로는 아무것도 통과 못 함" 도 고를 수 있게 한다
        above = {min(1.0, round(max(seen) + 0.0001, 4))} if seen else set()
        candidates.append(sorted(seen | above | {OFF}))
    best: dict[int, tuple] = {}
    for tau in itertools.product(*candidates):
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
    return [f"spatialcam.rag.threshold.{prefix}{s}={t:g}" for s, t in zip(SIGNALS, tau)]


def main() -> int:
    ap = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    ap.add_argument("results", type=Path, help="run_eval.py 결과 폴더(dev, 임계 없이)")
    ap.add_argument("--column", default="full", help="보정할 열의 CSV(기본 full — 운영과 같은 검색)")
    ap.add_argument("--queries", type=Path, default=Path(__file__).with_name("queries.yaml"))
    ap.add_argument("--max-loss", type=float, default=0.03, help="허용하는 hit@3 손실(비율, 기본 %(default)s = 3%%p)")
    ap.add_argument("--allow-split", action="store_true", help="dev 가 아닌 결과로도 계산(보고용 보정에는 쓰지 말 것)")
    args = ap.parse_args()

    rows = load(args.results, args.column, args.queries, args.allow_split)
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

    lines = [f"# 임계 보정 — {args.results} ({args.column}.csv)", "",
             f"정답 있는 질의 {answerable}문, 허용 손실 {args.max_loss:.0%}p → hit 최대 {budget}개까지 잃음. "
             f"τ 대상 {len(strict_rows)}문 · τ′ 대상 {len(relaxed_rows)}문(시간·사람 조건).", "",
             "| | hit@3 | 정답 없음 정확도 | 잘못된 정답 없음 |", "|---|---|---|---|",
             f"| 임계 없음 | {before['hit3']} | {before['no_match_accuracy']} | {before['false_no_match']} |",
             f"| 보정 후 | {after['hit3']} | {after['no_match_accuracy']} | {after['false_no_match']} |", "",
             "application.properties (−1 = 그 신호로는 항상 통과):", "", "```properties",
             *props("", tau), *props("relaxed.", tau_relaxed), "```", "",
             "손실별 최선(곡선): frontier.csv — group, 잃는 hit 수, 맞춘 정답 없음 수, 잘못된 정답 없음 수, 임계."]
    if any(t == OFF for t in tau) and any(t != OFF for t in tau):
        lines += ["", "주의: τ 에 −1 과 값이 섞였다 — −1 인 신호가 1위에 나오면 항상 통과한다(서버가 기동 시 WARN)."]
    (args.results / "calibration.md").write_text("\n".join(lines) + "\n", encoding="utf-8")
    print("\n".join(lines[4:8]))
    print("\n".join(props("", tau) + props("relaxed.", tau_relaxed)))
    print(f"-> {args.results / 'calibration.md'}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
