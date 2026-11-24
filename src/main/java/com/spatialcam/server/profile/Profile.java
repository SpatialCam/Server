package com.spatialcam.server.profile;

import java.time.Instant;
import java.util.List;

/**
 * 삭제되지 않은 프로필 1개.
 *
 * @param snapshotKey 대표 썸네일 키. 묶인 Unknown 의 스냅샷이 아직 업로드 전이면 null
 * @param localIds    묶인 엣지 Unknown id 들 (unknown-N, 정렬·중복 제거) — 동기화의 merged_from
 */
public record Profile(
        String profileId,
        String cameraId,
        String name,
        String snapshotKey,
        long version,
        List<String> localIds,
        Instant createdAt,
        Instant updatedAt
) {
}
