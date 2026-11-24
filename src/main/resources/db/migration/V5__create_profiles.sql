-- 등록된 사람 (REQ-02 "사용자가 이름 입력" 단계). 엣지 동기화(5단계 GetProfileChanges)의 원본.

-- 카메라별 프로필 변경 version 카운터.
-- 전역 시퀀스(nextval)를 쓰지 않는 이유: 시퀀스 번호는 커밋 순서와 무관하게 발급된다.
-- v=10 을 받은 트랜잭션보다 v=11 이 먼저 커밋되면, 그 사이에 엣지가 since=11 을 저장하고
-- 나중에 커밋된 v=10 변경을 영영 못 받는다. 카메라별 행을 UPDATE 하면 그 행의 잠금이 커밋까지
-- 유지되므로 같은 카메라의 변경은 version 순서대로만 커밋된다.
create table camera_profile_versions(
    camera_id       text        primary key,
    version         bigint      not null
);

create table profiles(
    profile_id      text        primary key,            -- 서버 발급. 엣지 unknown-N과 별개
    camera_id       text        not null,               -- 이 프로필을 쓰는 엣지 갤러리
    name            text,                                -- 사용자 입력 이름
    -- 묶인 Unknown 들의 Re-ID 임베딩 평균(L2 정규화). 엣지 갤러리 복원용 — 삭제 시 null
    embedding       real[],
    snapshot_key     text,                               -- 대표 썸네일
    version         bigint,                              -- 마지막 변경 version
    deleted         boolean     not null default false, -- 행을 지우면 엣지가 삭제를 알 수 없음
    created_at      timestamptz  not null default now(),
    updated_at      timestamptz  not null default now()
);

create index profiles_camera_version_idx on profiles (camera_id, version);

-- Unknown → 프로필 연결:
-- unknowns 가 이미 (camera_id, local_id, 감지 시각) 를 갖고 있어 별도 테이블은 같은 정보의 사본이 된다.
alter table unknowns add column profile_id text references profiles (profile_id);

create index unknowns_profile_idx    on unknowns (profile_id) where profile_id is not null;
create index unknowns_unassigned_idx on unknowns (detected_at desc) where profile_id is null;