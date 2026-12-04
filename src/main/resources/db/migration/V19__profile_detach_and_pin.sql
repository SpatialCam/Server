-- R2 (사용자 결정 2026-12-04): 등록된 사람에서 합쳐진 후보 빼기 (a) + 대표 사진 고르기 (b).

-- (a) 다시 만들기 표시: 후보를 뺀 변경의 version. 엣지 갤러리는 합칠 때 후보의 벡터를 프로필 안으로 옮겨(absorb) 어느 벡터가 어느
-- 후보에서 왔는지 모른다 → 뺀 후보의 벡터만 떼어 낼 수 없다. 그래서 동기화가 이 프로필을 지웠다가(Remove) 남은 후보로 새로
-- 만든다(Upsert, 같은 version). 같은 id 에 Upsert 만 보내면 엣지는 이름만 바꾸고 벡터는 그대로 둔다.
-- 프로필 행은 마지막 상태 하나라 "그 사이 뺀 적이 있다" 를 version 만으로는 알 수 없다 → 따로 둔다.
-- 변경분 요청(since)이 이 값보다 작으면 = 엣지가 아직 다시 만들지 않았다 → Remove+Upsert 쌍. null = 뺀 적 없음.
alter table profiles add column rebuild_version bigint;

-- (b) 사용자가 고른 대표 사진 = 이 프로필에 묶인 후보(감지) 하나. null = 자동(묶인 후보 중 가장 최근 사진, 기존 동작).
-- key 가 아니라 감지 id 로 두는 이유: 고른 후보가 빠지거나 사진이 지워지면(snapshot_status 'deleted') 감지 행으로 알아채고 자동으로
-- 돌아간다. profiles.snapshot_key 는 지금처럼 화면이 쓰는 사본(고른 후보의 key 또는 자동 값)이다.
-- unknowns 행은 지우지 않으므로(V12 — as-of 근거) 참조가 끊기지 않는다. 동기화에 싣지 않는다(엣지와 무관).
alter table profiles add column snapshot_event_id text references unknowns (event_id);

-- (a) 뺀 후보가 어느 사람에서 나왔는지: 후보 탭의 "혹시 이 사람?" 제안이 방금 뺀 그 사람을 다시 권하지 않게.
-- 다른 사람에 붙이면(profile_id 가 다시 채워지면) 지운다. 생체 정보가 아니다(프로필 id 만).
alter table unknowns add column detached_from text references profiles (profile_id);

-- 주의: profiles.snapshot_event_id → unknowns, unknowns.profile_id·detached_from → profiles 로 FK 가 순환한다(모두 NO ACTION).
-- 지금은 두 표 모두 행을 지우지 않아(tombstone·as-of 근거) 문제없다. 나중에 실제 삭제를 넣으면 참조를 먼저 비우는 순서와
-- detached_from·snapshot_event_id 인덱스(참조 검사용)를 함께 정할 것.
