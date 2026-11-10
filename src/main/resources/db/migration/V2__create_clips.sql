-- EdgeEventService.StreamVideoClip — 이벤트 1건당 클립 1개 (event_id 로 events 와 1:1).
-- Contract: SpatialCam/Proto edge_event.proto (ClipHeader)

create table clips (
    event_id        text        primary key,    -- events 에 FK 걸지 않음: 클립이 메타보다 먼저 올 수 있다
    camera_id       text        not null,
    object_key      text        not null,       -- 오브젝트 스토리지 키 (clips/<event_id>.mp4)
    content_type    text        not null,       -- "video/mp4"(fMP4) | "video/h264"(raw, 후퇴 경로) | 미래 형식
    size_bytes      bigint      not null,
    start_time      timestamptz,                -- 첫 패킷(키프레임) 시각
    end_time        timestamptz,
    event_time      timestamptz,                -- 재생 시 이벤트 위치 = event_time - start_time
    width           integer,
    height          integer,
    fps             integer,
    truncated       boolean     not null default false,  -- 요청 구간보다 짧음 (클립은 유효)
    keyframe_key    text,                       -- 대표 프레임 JPEG 키 (keyframes/<event_id>.jpg), 없으면 null
    received_at     timestamptz not null default now(),  -- 최초 수신
    updated_at      timestamptz not null default now()   -- 마지막 (재)수신
);

create index clips_camera_event_time_idx on clips (camera_id, event_time desc);