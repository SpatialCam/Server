"""라벨링용 이벤트 목록 CSV(rag_design 13.3 3번): 평가 사용자의 이벤트를 시간순으로, 정답 단위(episode_key)와 대표 프레임 링크와 함께.

    python3 eval/rag/export_events.py --t0 2026-12-05T19:00:00+09:00            # 재생 시작 시각 T0 기준 경과 초 열 포함
    python3 eval/rag/export_events.py --since 2026-12-05T00:00:00+09:00 --all-types

- 이벤트·설명·링크는 서버 API(GET /api/events, 평가 사용자 권한)로 읽는다 — 화면과 같은 값.
- episode_key 는 피드 응답에 없어서 Postgres 에서 읽는다(서버의 접기 식과 같은 식: Loitering 이면 payload 의 episode_id, 아니면 event_id —
  JdbcEventIndexStore.EPISODE_KEY). psql 을 못 부르면 Loitering 은 빈칸으로 두고 경고한다(STARTED·ENDED 를 손으로 묶어야 함).
- 링크(keyframe·clip·snapshot)는 기한이 있는 presigned URL — 만료되면 다시 뽑는다.
- 설명에는 등록 이름이 들어 있을 수 있다 → 결과는 git 에서 제외된 eval/rag/results/ 에 둔다.

라벨링 절차(README): t_minus_t0_s 를 대본 장면 시각과 대조 → 대표 프레임으로 눈 확인 → queries.yaml 의 relevant 에 episode_key.
"""

from __future__ import annotations

import argparse
import csv
import subprocess
import sys
from datetime import datetime, timedelta, timezone
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import evalclient  # noqa: E402

KST = timezone(timedelta(hours=9))
SEARCHABLE = {"FALL", "LOITERING", "TRANSIT"}   # 검색·인덱싱 대상(rag_design 4절)
PAGE = 200                                       # 피드 한 번의 상한(EventFeedService.MAX_LIMIT)
LOITERING_CODE = 1
FIELDS = ["event_id", "episode_key", "camera_id", "type", "occurred_at_kst", "t_minus_t0_s", "description",
          "person_name", "companions", "keyframe_url", "clip_url", "snapshot_url"]


def parse_time(value: str) -> datetime:
    t = datetime.fromisoformat(value.replace("Z", "+00:00"))
    if t.tzinfo is None:
        raise SystemExit(f"time needs a UTC offset: {value}")
    return t


def feed(client: evalclient.Client, since: datetime | None) -> list[dict]:
    """최신부터 과거로 페이지를 넘긴다. before 경계에 같은 시각의 이벤트가 걸쳐도 빠지지 않게 1 ms 겹쳐 읽고 id 로 중복을 뺀다."""
    events: dict[str, dict] = {}
    before = None
    while True:
        page = client.get("/api/events", limit=PAGE, before=before)
        new = [e for e in page if e["eventId"] not in events]
        for e in new:
            events[e["eventId"]] = e
        if len(page) < PAGE or not new:
            break
        oldest = min(parse_time(e["occurredAt"]) for e in page)
        if since is not None and oldest < since:
            break
        before = (oldest + timedelta(milliseconds=1)).astimezone(timezone.utc).isoformat().replace("+00:00", "Z")
    out = list(events.values())
    if since is not None:
        out = [e for e in out if parse_time(e["occurredAt"]) >= since]
    return sorted(out, key=lambda e: (parse_time(e["occurredAt"]), e["eventId"]))


def episode_keys(args, cameras: set[str]) -> dict[str, str] | None:
    """event_id → episode_key (Postgres). 실패하면 None."""
    if not cameras:
        return {}
    in_list = ",".join("'" + c.replace("'", "''") + "'" for c in sorted(cameras))
    sql = ("select e.event_id, case when e.type = 1 and coalesce(e.payload ->> 'episode_id', '') <> '' "
           "then e.payload ->> 'episode_id' else e.event_id end from events e where e.camera_id in (" + in_list + ")")
    # 읽기 전용 트랜잭션으로만(PGOPTIONS) — 이 스크립트가 DB 를 바꿀 일은 없고, 잘못 고친 SQL 이 쓰기를 하지 못하게
    cmd = ["docker", "exec", "-e", "PGOPTIONS=-c default_transaction_read_only=on", args.pg_container, "psql",
           "-U", args.pg_user, "-d", args.pg_db, "-tA", "-F", "\t", "-c", sql]
    try:
        res = subprocess.run(cmd, capture_output=True, text=True, timeout=60)
    except (OSError, subprocess.TimeoutExpired) as e:
        print(f"WARN psql unavailable ({e.__class__.__name__}) — episode_key of LOITERING left blank", file=sys.stderr)
        return None
    if res.returncode != 0:
        print(f"WARN psql failed (exit {res.returncode}) — episode_key of LOITERING left blank", file=sys.stderr)
        return None
    pairs = (line.split("\t") for line in res.stdout.splitlines() if "\t" in line)
    return {event_id: key for event_id, key in pairs}


def main() -> int:
    ap = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    evalclient.add_connection_args(ap)
    ap.add_argument("--t0", help="재생 시작 시각(ISO 8601 + offset) — t_minus_t0_s 열을 채운다")
    ap.add_argument("--since", help="이 시각 이후 이벤트만(ISO 8601 + offset)")
    ap.add_argument("--all-types", action="store_true", help="UNKNOWN_DETECTED 등 검색 대상이 아닌 종류도 포함")
    ap.add_argument("--pg-container", default="spatialcam-postgres-1")
    ap.add_argument("--pg-db", default="spatialcam")
    ap.add_argument("--pg-user", default="spatialcam")
    ap.add_argument("--out", type=Path, help="CSV 경로(기본 eval/rag/results/events-<시각>.csv)")
    args = ap.parse_args()

    t0 = parse_time(args.t0) if args.t0 else None
    since = parse_time(args.since) if args.since else None
    client = evalclient.connect(args)
    events = [e for e in feed(client, since) if args.all_types or e["type"] in SEARCHABLE]
    keys = episode_keys(args, {e["cameraId"] for e in events})

    out = args.out or Path(__file__).with_name("results") / f"events-{datetime.now().strftime('%Y%m%d-%H%M%S')}.csv"
    out.parent.mkdir(parents=True, exist_ok=True)
    with out.open("w", newline="", encoding="utf-8") as f:
        writer = csv.DictWriter(f, fieldnames=FIELDS)
        writer.writeheader()
        for e in events:
            at = parse_time(e["occurredAt"])
            clip = e.get("clip") or {}
            if keys is not None:
                key = keys.get(e["eventId"], e["eventId"])
            else:
                key = "" if e["typeCode"] == LOITERING_CODE else e["eventId"]
            writer.writerow({
                "event_id": e["eventId"],
                "episode_key": key,
                "camera_id": e["cameraId"],
                "type": e["type"],
                "occurred_at_kst": at.astimezone(KST).isoformat(timespec="milliseconds"),
                "t_minus_t0_s": f"{(at - t0).total_seconds():.1f}" if t0 else "",
                "description": e.get("description") or "",
                "person_name": e.get("personName") or "",
                "companions": len(e.get("companions") or []),
                "keyframe_url": clip.get("keyframeUrl") or "",
                "clip_url": clip.get("url") or "",
                "snapshot_url": e.get("snapshotUrl") or "",
            })
    episodes = len({keys.get(e["eventId"], e["eventId"]) for e in events}) if keys is not None else None
    print(f"{len(events)} events" + (f", {episodes} episodes" if episodes is not None else "") + f" -> {out}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
