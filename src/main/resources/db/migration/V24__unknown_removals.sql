-- 엣지에게 "그 로컬 Unknown(unknown-N)을 잊어라" 를 전하는 기록 (사용자 결정 2026-12-07).
-- 이름 없는 후보의 감지 이벤트를 지우면 서버에서는 후보가 사라지지만 엣지 갤러리에는 그 unknown 이 남아, 그 사람은 계속 같은
-- 번호로 관측에 흡수되고 새 후보(UnknownDetected)가 다시 생기지 않는다. 프로필 동기화(GetProfileChanges)가 이 행을
-- ProfileRemove(profile_id = local_id, rebuild_version = 0) 로 낸다 — 엣지는 그 unknown 을 지우고 화면의 사람을 다시 식별한다.
--
-- version: 그 카메라의 프로필 version 카운터(camera_profile_versions)에서 받는다 — 프로필 변경과 한 줄로 순서가 선다.
-- 한 카메라에서 version 은 변경마다 하나라 (camera_id, version) 이 키다.
-- event_id · detected_at: 지운 감지. 내보낼 때 "그 로컬 id 의 더 나중 감지가 없을 때만" 을 확인하는 기준이다 — 엣지는 크래시 뒤
-- 같은 번호를 다른 사람에게 다시 붙이므로(V3 주석), 그 뒤라면 이 기록으로 새 사람의 unknown 을 지우면 안 된다.
-- 행은 지우지 않는다(프로필 tombstone 과 같다 — 오래 꺼져 있던 엣지도 받아야 한다).
create table unknown_removals (
    camera_id   text        not null,
    version     bigint      not null,
    local_id    text        not null,
    event_id    text        not null,
    detected_at timestamptz not null,
    removed_at  timestamptz not null default now(),
    primary key (camera_id, version)
);
