-- 대표 사진의 원형 영역(사용자 결정 2026-12-04, 재동결 전): 고른 대표 사진 위의 정규화 사각형 [0, 1] — 화면이 이 영역을 원으로
-- 잘라 보인다. 새 이미지는 만들지 않는다(원본 사진 그대로, 좌표만). null = 영역 없음(화면 기본 맞춤).
-- 영역은 그 사진에만 의미가 있다 → 대표 사진(snapshot_key)이 바뀌면 지운다(서버 코드가 같은 문장에서).
alter table profiles
    add column snapshot_crop_x double precision,
    add column snapshot_crop_y double precision,
    add column snapshot_crop_w double precision,
    add column snapshot_crop_h double precision,
    add constraint profiles_snapshot_crop_all_or_none check (
        (snapshot_crop_x is null) = (snapshot_crop_y is null)
        and (snapshot_crop_x is null) = (snapshot_crop_w is null)
        and (snapshot_crop_x is null) = (snapshot_crop_h is null));
