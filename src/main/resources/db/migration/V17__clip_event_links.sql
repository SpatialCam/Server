-- 클립 1개 ↔ 이벤트 N개 (엣지 클립 병합, ClipHeader.extra_event_ids — Proto b299b48).
-- 같은 순간의 이벤트 여러 개가 클립 하나를 같이 쓴다: clips 행은 대표 event_id 하나로 남고(V2 그대로),
-- 여기 적힌 이벤트도 그 클립을 가리킨다. 읽는 쪽은 "그 이벤트 자신의 클립 → 없으면 연결된 클립" 순서로 고른다(ClipLinks).
--
-- events 에 FK 걸지 않음: 연결된 이벤트의 메타(SendMetadata)는 클립보다 늦게 올 수 있다 → 연결은 이벤트 도착과 무관하게 남기고,
--   조회 시점의 join 이 순서와 상관없이 맞춰 준다.
-- clips 에는 FK 를 건다(삭제 동작은 기본값 = 거부): 연결이 남은 클립 행을 지우려 하면 실패한다. 지금 서버에 클립 삭제 코드는 없다 —
--   생기면 "연결된 이벤트가 하나라도 남아 있으면 클립을 지우지 않는다"(proto 계약, refcount)를 그 코드가 먼저 처리해야 한다.
-- camera_id: 클립을 올린(인증된) 기기의 카메라. 조회는 연결 행의 카메라 = 이벤트의 카메라일 때만 쓴다 — event_id 는 엣지가 정하는
--   문자열이라, 다른 카메라 기기가 남의 event_id 를 적어 자기 영상을 남의 이벤트에 붙이지 못하게(심층 방어).
-- 재전송(같은 대표 event_id)은 이 클립의 연결을 그 헤더의 목록으로 바꾼다(멱등, JdbcClipStore).
create table clip_event_links (
    event_id        text        not null,                                   -- 연결된(합쳐진) 이벤트
    clip_event_id   text        not null references clips (event_id),       -- 클립의 대표 event_id
    camera_id       text        not null,
    linked_at       timestamptz not null default now(),
    primary key (event_id, clip_event_id),
    check (event_id <> clip_event_id)
);

-- 재전송 때 그 클립의 연결을 바꾸는 delete 용 (조회는 PK 앞부분 event_id 로).
create index clip_event_links_clip_idx on clip_event_links (clip_event_id);
