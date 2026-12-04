package com.spatialcam.server.profile;

import java.time.Instant;
import java.util.List;

/**
 * 삭제되지 않은 프로필 1개.
 *
 * @param snapshotKey 대표 썸네일 키. 묶인 Unknown 의 스냅샷이 아직 업로드 전이면 null
 * @param localIds    묶인 엣지 Unknown id 들 (unknown-N, 정렬·중복 제거) — 동기화의 merged_from
 * @param snapshotEventId 사용자가 고른 대표 사진의 감지 id (V19). null = 자동(가장 최근 사진)
 * @param snapshotCrop    대표 사진 위의 원형 영역 (V20). null = 없음
 */
public record Profile(
        String profileId,
        String cameraId,
        String name,
        String snapshotKey,
        long version,
        List<String> localIds,
        Instant createdAt,
        Instant updatedAt,
        String snapshotEventId,
        SnapshotCrop snapshotCrop
) {
}
