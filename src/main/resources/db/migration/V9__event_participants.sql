-- 이벤트 장면의 대상들 (REQ-03 "누구와 함께 있을 때" 검색). EventDTO 의 주체(track_id/box/profile_id) 1행 +
-- EventDTO.present(장면 동반 대상, proto 18) n행. "엄마가 나온 이벤트" 를 주체·동반 구분 없이 이 테이블 하나로 찾는다.
--
-- 값은 엣지가 보낸 그대로다. 해석 규칙(로컬 id → 등록 프로필, 사람 클래스만)은 읽을 때 적용한다 — 규칙이 바뀌어도
-- 데이터를 고칠 필요가 없게(LocalIdResolution). 생체 정보(임베딩)는 없다: 프로필을 지워도 남는 건 로컬 id 문자열뿐이고
-- 이름은 읽을 때 풀린다.
--
-- ordinal: 0 = 주체, 1..n = present 의 순서(엣지가 정한 순서: 등록 → unknown-N → 미해석, track_id 오름차순).
--   PK 를 (event_id, track_id) 로 하지 않는다 — 엣지가 같은 트랙을 두 번 넣는 버그가 나도 insert 가 깨지지 않게
--   (깨지면 이벤트 저장 전체가 실패해 엣지가 재전송을 반복하거나 dead-letter 로 버린다).
-- camera_id, wall_time: events 에서 복사. events 는 insert 전용(수정 경로 없음)이라 어긋나지 않고, 수신 때 events 와
--   한 문장으로 같이 쓴다(JdbcEventStore). 덕분에 사람 검색이 events 조인 없이 인덱스 하나로 끝나고, 소유 격리
--   (camera_id in 내 카메라)도 이 테이블만으로 된다.
-- 삭제: 이벤트를 지우면 같이 지워진다(on delete cascade, RAG 6-3). 숨김은 events 쪽 플래그로 두고 여기에 복사하지 않는다.
-- 전제: 서버 단일 인스턴스 — V9 위에서 구버전 서버가 이벤트를 insert 하면 그 이벤트의 주체 행이 빠진다(구버전은 이 테이블을 모른다).
-- V10 = RAG event_index.
create table event_participants (
    event_id      text        not null,
    ordinal       smallint    not null check (ordinal >= 0),
    role          text        not null check (role in ('SUBJECT', 'COMPANION')),
    camera_id     text        not null,
    wall_time     timestamptz not null,
    track_id      integer     not null,
    class_id      integer     not null,       -- COCO id (엣지 판정 대상: 기본 person 0 / cat 15 / dog 16)
    box_x         integer,                    -- 원본 프레임 px (events.frame_width/height 기준), 미설정이면 null
    box_y         integer,
    box_w         integer,
    box_h         integer,
    profile_id    text,                       -- 엣지가 보낸 그대로 (unknown-N 또는 서버 프로필 id), 빈 값이면 null
    profile_known boolean     not null default false,
    primary key (event_id, ordinal),
    check ((role = 'SUBJECT') = (ordinal = 0))
);

-- 기존 이벤트의 주체를 채운다 (동반 대상은 V9 전 이벤트에 없다 — 구 엣지/구 서버). 서버 부팅 때 gRPC 수신 전에
-- 한 트랜잭션으로 실행된다. UNKNOWN_DETECTED 등 모든 종류를 넣는다 — 종류는 조회 쪽에서 거른다.
-- 순서: 표 생성 → backfill → FK·인덱스. 행마다 FK 검사·인덱스 갱신을 하지 않고 다 넣은 뒤 한 번에 만든다.
-- 한계: Flyway 는 앱 커넥션(socketTimeout 기본 10 s)으로 실행되므로 events 가 아주 크면(수백만 행) 이 문장이 시간
--   초과로 실패할 수 있다(전체 롤백, 부팅 실패). 지금 규모(개발·시연, 수천 행)는 1초 미만이라 문제없다. 커지면
--   이 단계만 따로 늘린 timeout 으로 실행하거나 나눠서 채운다.
insert into event_participants (event_id, ordinal, role, camera_id, wall_time, track_id, class_id,
                                box_x, box_y, box_w, box_h, profile_id, profile_known)
select event_id, 0, 'SUBJECT', camera_id, wall_time, track_id, class_id,
       box_x, box_y, box_w, box_h, profile_id, profile_known
from events;

alter table event_participants
    add constraint event_participants_event_fk
        foreign key (event_id) references events (event_id) on delete cascade;

-- 사람 검색: 해석 규칙이 (camera_id, 로컬 id) 짝을 내놓으면 그 짝의 이벤트를 시간순으로.
create index event_participants_person_idx
    on event_participants (camera_id, profile_id, wall_time desc)
    where profile_id is not null;
