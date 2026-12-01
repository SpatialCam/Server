-- RAG 6-2: 이미지 벡터의 실패 상태를 텍스트와 분리한다 (6-2 계획 B, 사용자 결정 2026-12-01).
--
-- V10 의 attempts·next_attempt_at 은 텍스트 전용이 된다. 공유하면 깨진 대표 프레임 하나가 5번 실패할 때 그 이벤트의
-- 텍스트 재렌더링(6-3 이름 변경·태그 수정)까지 영구히 막힌다 — 이미지는 텍스트보다 실패할 이유가 많다(디코딩 불가 JPEG,
-- 지워진 오브젝트 등). last_error 는 마지막 오류 하나(어느 쪽이든)로 그대로 공유한다.
--
-- image_skipped = 이미지 벡터를 만들지 않기로 확정한 사유(대표 프레임 오브젝트 없음·디코딩 불가·포기 등). 값이 있으면
-- due 의 이미지 할 일에서 빠진다. 포인트 존재 판단(text_hash ∨ image_indexed_at)에는 쓰지 않는다 — 벡터를 쓴 것이 아니다.
-- resetPoint·resetAll(Qdrant 포인트·컬렉션이 사라짐)은 셋 다 비운다(다시 시도).
alter table event_index
    add column image_attempts        integer not null default 0,
    add column image_next_attempt_at timestamptz,
    add column image_skipped         text,
    add constraint event_index_image_attempts_nonneg check (image_attempts >= 0);
