-- 이벤트를 판정한 원본 프레임 크기 (EventDTO.frame_width / frame_height, px, box 와 같은 좌표계).
-- 대표 프레임(클립 해상도로 축소)에서 box 를 crop 할 때 축소 비율의 분모 — rag_design 6절 "crop 좌표".
-- null = 모름: wire 값 0 (구 엣지, 프레임 없이 닫힌 관측 단절 Ended). 이때는 person 벡터를 만들지 않는다.
-- V7 은 4d-2c(feed_seen) 몫.
alter table events
    add column frame_width  integer,
    add column frame_height integer;
