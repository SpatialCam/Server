"""queries.yaml 형식 검사 + 범주·split 집계.

    python3 eval/rag/check_queries.py                 # 형식 오류만 실패, 라벨 안 된 질의는 경고
    python3 eval/rag/check_queries.py --strict        # 평가 직전: 라벨·reference_time 누락, 50문 미만, split 별 no_match 없음도 실패

필요: PyYAML (`pip install pyyaml`).
"""

from __future__ import annotations

import argparse
import re
import sys
from collections import Counter
from datetime import datetime
from pathlib import Path

import yaml

SPLITS = ("dev", "test")
CATEGORIES = ("situation", "appearance", "time", "person", "compound", "no_match")
REQUIRED = ("id", "split", "category", "query", "relevant", "reference_time")
ALLOWED = set(REQUIRED) | {"note"}
ID_PATTERN = re.compile(r"^[a-z]{3}-\d{3}$")
MAX_QUERY_CHARS = 200          # POST /api/search 제한 (rag_design 11절)
MIN_QUERIES = 50               # 13.1


def check(doc) -> tuple[list[str], list[dict]]:
    errors: list[str] = []
    if not isinstance(doc, dict) or doc.get("version") != 1 or not isinstance(doc.get("queries"), list):
        return ["top level must be {version: 1, queries: [...]}"], []
    queries = doc["queries"]
    seen: set[str] = set()
    for i, q in enumerate(queries):
        where = f"queries[{i}]"
        if not isinstance(q, dict):
            errors.append(f"{where}: must be a mapping")
            continue
        where = f"queries[{i}] ({q.get('id', '?')})"
        missing = [k for k in REQUIRED if k not in q]
        extra = sorted(set(q) - ALLOWED)
        if missing:
            errors.append(f"{where}: missing {missing}")
        if extra:
            errors.append(f"{where}: unknown keys {extra}")
        qid = q.get("id")
        if not isinstance(qid, str) or not ID_PATTERN.match(qid):
            errors.append(f"{where}: id must look like 'sit-001'")
        elif qid in seen:
            errors.append(f"{where}: duplicate id")
        else:
            seen.add(qid)
        if q.get("split") not in SPLITS:
            errors.append(f"{where}: split must be one of {SPLITS}")
        if q.get("category") not in CATEGORIES:
            errors.append(f"{where}: category must be one of {CATEGORIES}")
        text = q.get("query")
        if not isinstance(text, str) or not text.strip() or len(text) > MAX_QUERY_CHARS:
            errors.append(f"{where}: query must be 1..{MAX_QUERY_CHARS} chars")
        rel = q.get("relevant")
        if not isinstance(rel, list) or not all(isinstance(r, str) and r for r in rel):
            errors.append(f"{where}: relevant must be a list of episode_key strings")
        elif len(set(rel)) != len(rel):
            errors.append(f"{where}: relevant has duplicates")
        elif q.get("category") == "no_match" and rel:
            errors.append(f"{where}: no_match must have relevant: []")
        if "reference_time" in q and q["reference_time"] is not None and parse_reference_time(q["reference_time"]) is None:
            errors.append(f"{where}: reference_time must be ISO 8601 with offset, e.g. 2026-12-08T21:00:00+09:00")
    return errors, queries


def parse_reference_time(value) -> datetime | None:
    """YAML 은 따옴표 없는 타임스탬프를 datetime 으로 읽는다 → 문자열·datetime 둘 다 받고, 오프셋 없는 값은 거부(모호함)."""
    if isinstance(value, str):
        try:
            value = datetime.fromisoformat(value)
        except ValueError:
            return None
    if not isinstance(value, datetime) or value.tzinfo is None:
        return None
    return value


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("path", nargs="?", default=Path(__file__).with_name("queries.yaml"), type=Path)
    ap.add_argument("--strict", action="store_true")
    args = ap.parse_args()

    errors, queries = check(yaml.safe_load(args.path.read_text(encoding="utf-8")))
    if errors:
        print("\n".join(f"ERROR {e}" for e in errors))
        return 1

    counts = Counter((q["split"], q["category"]) for q in queries)
    print(f"{args.path}: {len(queries)} queries")
    print("| category | " + " | ".join(SPLITS) + " |")
    print("|---|" + "---|" * len(SPLITS))
    for c in CATEGORIES:
        print(f"| {c} | " + " | ".join(str(counts[(s, c)]) for s in SPLITS) + " |")

    unlabeled = [q["id"] for q in queries if q["category"] != "no_match" and not q["relevant"]]
    no_time = [q["id"] for q in queries if q["reference_time"] is None]
    problems = []
    if unlabeled:
        problems.append(f"{len(unlabeled)} queries have no relevant yet: {', '.join(unlabeled)}")
    if no_time:
        problems.append(f"{len(no_time)} queries have no reference_time yet: {', '.join(no_time)}")
    if len(queries) < MIN_QUERIES:
        problems.append(f"{len(queries)} queries < {MIN_QUERIES} (13.1)")
    for s in SPLITS:
        if counts[(s, "no_match")] == 0:
            problems.append(f"split {s} has no no_match query")
    for p in problems:
        print(("ERROR " if args.strict else "WARN ") + p)
    return 1 if args.strict and problems else 0


if __name__ == "__main__":
    sys.exit(main())
