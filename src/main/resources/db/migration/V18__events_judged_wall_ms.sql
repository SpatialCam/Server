-- 판정 시각 (proto EventDTO.judged_wall_ms = 20, Unix epoch ms UTC) — 엣지가 이 이벤트를 판정한 프레임의 시각.
-- box·frame 크기·클립 대표 프레임(UnknownDetected 는 snapshot) 이 이 시점의 것이다. wall_time(발생 시각)은 엣지가 판정보다
-- 앞당겨 싣는다(행동 직전부터 보이게) → 판정 ≥ 발생.
--
-- null = 모름(이 필드 이전의 엣지, 업그레이드 전 엣지에 보관됐던 이벤트, proto 의 0) → 읽는 쪽은 wall_time 으로 후퇴(기존 동작).
-- 쓰임: 사진 시각·후보 장면 프레임의 offsetSec. 정렬·검색·피드 순서·클립 재생 위치는 wall_time 그대로(사용자 결정 —
-- 앞당긴 발생 시각은 "그 전 상황도 보이게" 하려는 것) → 인덱스 없음.
-- epoch ms 그대로(bigint): proto 값과 1:1, 환산 오차·시간대 해석이 끼지 않는다. 기존 행은 null 로 남는다(채울 원본 없음 —
-- raw 에도 이 필드가 없다).
alter table events add column judged_wall_ms bigint
    constraint events_judged_wall_ms_positive check (judged_wall_ms is null or judged_wall_ms > 0);
