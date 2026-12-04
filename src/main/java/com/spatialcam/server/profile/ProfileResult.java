package com.spatialcam.server.profile;

import java.time.Instant;
import java.util.List;

/**
 * 서비스가 돌려주는 프로필 1개. {@link Profile}(저장 모델)과 다른 점: 스냅샷이 저장소 key 가 아니라
 * 바로 열 수 있는 시간 제한 링크다 — "썸네일을 볼 수 있는 링크"는 HTTP 가 아닌 업무 기능이라 서비스가 만든다.
 *
 * @param snapshotUrl presigned URL (만료되면 다시 조회해 새 링크를 받는다). 썸네일이 아직 없으면 null
 * @param localIds    이 사람으로 묶인 엣지 Unknown id (unknown-N) — 동기화의 merged_from
 * @param snapshotPinned 대표 사진을 사용자가 골랐다(false = 자동: 묶인 후보 중 가장 최근 사진)
 * @param snapshotCrop   대표 사진 위의 원형 영역(정규화 사각형), 없으면 null
 */
public record ProfileResult(
        String profileId,
        String cameraId,
        String name,
        String snapshotUrl,
        List<String> localIds,
        long version,
        Instant createdAt,
        Instant updatedAt,
        boolean snapshotPinned,
        SnapshotCrop snapshotCrop) {
}