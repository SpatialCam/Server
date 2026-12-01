-- 주체의 가구·고정물 기준 위치 (EventDTO.places, Proto 36cc84f — REQ-03 "소파 위에서", "TV 앞에서").
--
-- 엣지가 판정한 관계(위 ON / 앞 IN_FRONT)를 이벤트별 0~4행으로. 서버는 판정하지 않고 받은 그대로 저장한다 — 문장 수식어
-- (렌더러)와 검색은 다음 단계(6-3 description·재렌더링과 묶음)에서 이 표를 읽는다.
--
-- event_participants(V9)와 같은 모양·규칙: (event_id, ordinal) PK, events 삭제 시 cascade, events insert 와 같은 한 문장
-- (이벤트가 새로 들어갔을 때만 — 재전송은 0행). camera·시각은 복사하지 않는다(사람 검색처럼 이 표만으로 거르는 질의가 없다 —
-- 필요해지면 그때 events 와 join).
--
-- 수용 규칙(Proto 주석과 같음): 모르는 class_id·relation 도 원래 숫자로 저장(거부하지 않음 — forward-compat), relation 0
-- (UNSPECIFIED)은 저장하지 않음, 이벤트당 상한 4(넘는 것은 버림 — 원본은 events.raw 에 그대로), box 가 없거나 폭·높이가 0 이면
-- null. CHECK 는 매퍼가 이미 거른 범위를 DB 에서 한 번 더 지킨다(어기면 이벤트 저장 전체가 실패하므로 매퍼가 먼저 거른다).
--
-- 메모(2026-12-01 검토):
--   * ordinal 은 매퍼가 거른 뒤의 순서로 다시 매긴다(엣지 원래 위치가 아님 — UNSPECIFIED 등을 버리면 당겨진다).
--   * box 의 좌표 범위(프레임 안인지)는 검사하지 않는다 — 렌더러·대시보드가 쓸 때 frame_width/height 로 자른다.
--   * 같은 class_id 에 box 가 둘 다 null 인 행이 겹칠 수 있다(엣지가 같은 가구를 두 번 실음) — 문장 수식어는 렌더러가 중복을
--     없앤다.
--   * 이 표를 모르는 구버전 서버가 이벤트를 저장하면 places 행이 생기지 않는다(raw 에는 남음) — 서버는 한 버전만 운영한다는
--     전제. 필요하면 raw 에서 다시 채울 수 있다.
create table event_places (
    event_id  text     not null,
    ordinal   smallint not null,              -- 엣지 순서(확실한 순), 0 부터
    class_id  integer  not null,              -- COCO id (기본: couch 57, bed 59, chair 56, bench 13, dining table 60,
                                              --   tv 62, refrigerator 72, oven 69, sink 71, toilet 61, microwave 68)
    relation  smallint not null,              -- proto PlaceRelation 원래 숫자: 1 ON(위), 2 IN_FRONT(앞), 그 밖 = 서버가 모름
    box_x     integer,                        -- 가구 박스, 원본 프레임 px (events.frame_width/height 기준), 없으면 null
    box_y     integer,
    box_w     integer,
    box_h     integer,
    primary key (event_id, ordinal),
    constraint event_places_event_fk
        foreign key (event_id) references events (event_id) on delete cascade,
    constraint event_places_ordinal_range check (ordinal between 0 and 3),
    constraint event_places_class_nonneg check (class_id >= 0),
    constraint event_places_relation_known check (relation > 0),
    constraint event_places_box_complete
        check ((box_x is null) = (box_y is null) and (box_x is null) = (box_w is null) and (box_x is null) = (box_h is null)),
    constraint event_places_box_positive check (box_w is null or (box_w > 0 and box_h > 0))
);
