-- EdgeEventService.SendMetadata
-- Contract: SpatialCam/Proto edge_event.proto

create table events (
    event_id        text        primary key,
    camera_id       text        not null,
    type            integer     not null,       -- EventType 숫자 그대로, 서버가 모르는 값(unrecognized)도 저장
    track_id        integer     not null,
    class_id        integer     not null,       -- COCO id
    box_x           integer,
    box_y           integer,
    box_w           integer,
    box_h           integer,
    semantic_tag     text,                       -- describe() 문장, RAG 텍스트 임베딩 입력
    profile_id      text,                       -- 카메라 로컬 -> 서버 키는 (camera_id, profile_id)
    profile_known   boolean     not null default false,
    payload         jsonb,                      -- oneof 내용 (대용량/벡터 제외), 미설정/미인식이면 null
    wall_time       timestamptz not null,       -- 발생 시각 = wall_time_unix_ms. 정렬, 검색 기준
    received_at     timestamptz not null default now(), -- 수신 시각 (진단용)
    raw             bytea       not null        -- eventDTO 원본 직렬화 (모르는 필드 포함 보존)
);

create index events_camera_time_idx     on events (camera_id, wall_time desc);
create index events_profile_time_idx    on events (camera_id, profile_id, wall_time desc);