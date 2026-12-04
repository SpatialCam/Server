-- 카메라 연속 녹화 조각(체류 전체 영상, 사용자 결정 12-04 — Proto 85ac1eb ClipHeader 14–18).
-- 이벤트 클립(clips)과 따로 둔다: 조각은 이벤트에 묶이지 않고 run(끊김 없는 녹화 한 번) 안의 순번으로 식별된다.
-- 키 (camera_id, run_id, segment_index): camera_id = 올린(인증된) 기기. run_id·episode_id 는 "<camera_id>-" 접두어가 수신 단계에서
--   검사되지만 키에도 카메라를 넣어, 다른 카메라 행과 절대 섞이지 않게 한다. 같은 키 재전송 = 덮어쓰기(멱등, 순서 무관).
-- 체류 ↔ 조각 연결은 저장하지 않는다: 조각에 "적힌" episode(segment_episodes)와 체류 이벤트(events)로 읽을 때 창을 계산한다
--   (조각이 메타보다 먼저 와도, 순서가 바뀌어도 같은 결과 — 갱신할 연결 상태가 없다).
-- events 에 FK 없음: 체류 메타가 끝내 오지 않을 수 있다(그런 조각은 24 h 뒤 GC).
create table recording_segments (
    camera_id      text        not null,
    run_id         text        not null,                              -- "<camera_id>-<process_start_ms>-r<seq>"
    segment_index  integer     not null check (segment_index >= 0),
    start_wall_ms  bigint      not null,                              -- 첫 키프레임, Unix ms
    end_wall_ms    bigint      not null,                              -- 배타적 끝 (EXTINF = end − start)
    segment_end    smallint    not null check (segment_end in (1, 2, 3)),   -- proto SegmentEnd: 1 CONTINUES 2 RUN_END 3 INTERRUPTED
    content_type   text        not null,                              -- video/mp2t | video/mp4(fMP4) | 모르는 값(저장만, 재생 목록 제외)
    init_size      integer     not null default 0 check (init_size >= 0),   -- fMP4 init(ftyp+moov) 바이트, TS 면 0
    total_bytes    bigint      not null check (total_bytes > 0),
    truncated      boolean     not null default false,
    object_key     text        not null,
    received_at    timestamptz not null default now(),                -- 마지막 수신(재전송 포함) — run 끝 판정·GC 기준
    primary key (camera_id, run_id, segment_index),
    check (end_wall_ms > start_wall_ms),
    check (init_size < total_bytes)
);

-- 조각에 적힌 체류(엣지가 최대 16개). 재전송은 그 조각의 행을 교체한다.
-- PK 앞부분 (camera_id, episode_id) = 재생 목록·GC 의 조회 경로(체류 → run 들).
create table segment_episodes (
    camera_id      text    not null,
    episode_id     text    not null,
    run_id         text    not null,
    segment_index  integer not null,
    primary key (camera_id, episode_id, run_id, segment_index),
    foreign key (camera_id, run_id, segment_index)
        references recording_segments (camera_id, run_id, segment_index) on delete cascade
);

-- GC(수신 24 h 뒤 고아 정리)의 범위 조회용(검토 후속 3 — verify1204·운영에 V21 적용 전이라 이 파일에 넣는다).
create index recording_segments_received_idx on recording_segments (received_at);

-- 체류 이벤트 찾기(재생 창의 체류 시각, 조각 도착 신호의 대상 이벤트) — 피드마다·조각마다 돈다(검토 S4). type 1 = LOITERING.
create index events_loitering_episode_idx on events (camera_id, (payload ->> 'episode_id')) where type = 1;

-- 재전송 교체·cascade 삭제용.
create index segment_episodes_segment_idx on segment_episodes (camera_id, run_id, segment_index);
