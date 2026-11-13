-- 미등록 사람 감지 (EVENT_TYPE_UNKNOWN_DETECTED, UnknownData). REQ-02 의 "Unknown 수신" 단계.
-- 사용자가 이름을 붙이기 전까지의 후보 목록

create table unknowns(
    event_id        text        primary key,     -- UnknownDetected 이벤트 (events 와 1:1)
    camera_id       text        not null,
    -- 엣지 갤러리의 임시 id (unknown-N). 카메라 로컬이고 유일하지 않다:
    -- 엣지 갤러리는 정상 종료 때만 저장되므로 크래시 후엔 같은 번호가 다른 사람에게 다시 붙을 수 있다.
    -- → 키로 쓰지 않고, 같은 local_id 중 가장 최근 감지가 현재 엣지 갤러리의 그 사람이다.
    local_id        text        not null,
    detected_at     timestamptz not null, -- 이벤트 발생 시각 (wall_time)
    embedding       real[],               -- OSNet 512-d, L2 정규화 (Re-ID 공간). 엣지 동기화 복원용
    best_score      real,                 -- 임계 미달 최고 후보 점수 (-1 = 엣지 갤러리 비어 있었음)
    best_profile_id text,                 -- 그 후보 — "혹시 이 사람?" 제안용
    -- 스냅샷은 이벤트 수신과 분리해 비동기로 오브젝트 스토리지에 옮긴다 (원본은 events.raw 에 있다)
    snapshot_status text        not null default 'pending'
        check (snapshot_status in ('pending', 'stored', 'absent')),
    snapshot_key    text,                 -- stored 일 때 snapshots/<event_id>.jpg
    received_at     timestamptz not null default now()
);

create index unknowns_camera_local_idx on unknowns (camera_id, local_id, detected_at desc);
create index unknowns_snapshot_pending_idx on unknowns(received_at) where snapshot_status = 'pending';