-- 프로필 삭제 = 그 사람의 생체 정보(얼굴 사진·Re-ID 벡터) 실제 삭제 (사용자 결정 2026-12-01).
--
-- 'deleted' = 이 감지의 얼굴 사진을 지우기로 확정했다. 묶인 프로필이 삭제되면 같은 트랜잭션에서 이 값이 되고
-- (events.raw 의 snapshot_jpeg·embedding 도 그때 지움), 오브젝트 스토리지의 사진은 커밋 뒤에 지운다.
-- snapshot_key 는 스토리지 삭제가 끝날 때까지 남겨 둔다 — 실패하면 sweep 이 이 키로 다시 지운다(남아 있으면 = 아직 안 지워짐).
-- pending 이던 감지도 'deleted' 가 되므로 SnapshotMaterializer(pending 만 처리)가 나중에 다시 올리지 않는다.
-- unknowns 행 자체(camera_id·local_id·detected_at·profile_id)는 남긴다 — 로컬 id as-of 해석의 근거(생체 정보 아님).
alter table unknowns drop constraint unknowns_snapshot_status_check;
alter table unknowns add constraint unknowns_snapshot_status_check
    check (snapshot_status in ('pending', 'stored', 'absent', 'deleted'));

-- sweep 이 "지우기로 했는데 스토리지에 아직 남은 사진" 을 찾는 조건 — 대부분 0행이라 부분 인덱스로 작게.
create index unknowns_snapshot_erase_idx on unknowns (event_id)
    where snapshot_status = 'deleted' and snapshot_key is not null;
