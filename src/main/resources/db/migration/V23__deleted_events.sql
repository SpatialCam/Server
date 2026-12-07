-- 지운 이벤트의 기록(tombstone) — 엣지 재전송으로 지운 이벤트·클립이 되살아나지 않게 한다(이벤트 삭제, 사용자 결정 12-07).
-- 엣지는 ack 받지 못한 이벤트·클립을 보관했다가 원래 id·시각 그대로 다시 보낸다. 재전송에 나이 상한이 없다(Redis outbox 는 개수,
--   스풀은 용량만 본다 — 엣지 e255566 확인): 기기가 몇 주 꺼져 있다 켜져도 옛 것이 다시 온다. 그래서 이 표는 <만료시키지 않는다>
--   (영구 보관, 사용자 결정 12-07). 행은 작다(id 몇 개).
-- 수신은 이 표에 있는 것을 저장하지 않고 "이미 받은 것" 처럼 OK 로 응답한다(거부하면 엣지가 dead-letter 로 보내거나 계속 재전송한다).
--
-- (camera_id, event_id) 가 키다: event_id 는 엣지가 정하는 문자열이라 카메라마다 따로 본다 — 한 카메라의 기록이 다른 카메라의
--   같은 id 를 막거나, 그 카메라의 삭제를 막지 않게.
-- episode_id: 지운 것이 체류(LOITERING)면 그 체류. <한 번 적힌 뒤에는 바꾸지 않는다> — 이 값은 "그 체류의 이벤트를 모두 지운다" 는
--   근거라, 사용자의 삭제(와 그때 읽은 서버의 행)만 정한다. 빈 문자열로 적지 않는다(null).
--   이어서: 체류는 통째로 지우므로(같은 episode 의 STARTED·ENDED 전부), 삭제 뒤에 처음 오는
--   그 체류의 이벤트(진행 중이던 체류의 ENDED 등 — event_id 가 새것)도 이 열로 막는다. 체류가 아니면 null.
-- deleted_by: 지운 사용자(users.id). FK 를 걸지 않는다 — 계정이 없어져도 기록은 남아야 한다.
-- vectors_purged_at: 검색 벡터(Qdrant 포인트)를 지운 시각. null = 아직. 벡터 정리 작업이 채운다(event_index 행은 events 삭제와 함께
--   cascade 로 사라져, 지울 포인트를 아는 곳이 여기뿐이다). 저장된 적 없는 이벤트의 기록은 처음부터 채워서 넣는다.
create table deleted_events (
    camera_id          text        not null,
    event_id           text        not null,
    episode_id         text        check (episode_id <> ''),
    deleted_at         timestamptz not null default now(),
    deleted_by         bigint,
    vectors_purged_at  timestamptz,
    primary key (camera_id, event_id)
);

-- 체류 이벤트 수신 때 "이 카메라의 이 체류가 지워졌는가".
create index deleted_events_episode_idx on deleted_events (camera_id, episode_id) where episode_id is not null;

-- 벡터 삭제 할 일.
create index deleted_events_vectors_pending_idx on deleted_events (deleted_at) where vectors_purged_at is null;
