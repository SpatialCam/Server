package com.spatialcam.server.unknown;

import java.time.Instant;

/**
 * unknowns 테이블 1행 (스냅샷 상태 제외 — 수신 시점엔 항상 pending).
 *
 * @param localId       엣지 갤러리 임시 id (unknown-N). 유일하지 않음 — V3 주석 참고
 * @param embedding     Re-ID 특징. 엣지가 비워 보냈으면 길이 0
 * @param bestScore     임계 미달 최고 후보 점수 (-1 = 갤러리 비어 있었음)
 * @param bestProfileId 그 후보. 없으면 null
 */
public record UnknownDetection(
        String eventId,
        String cameraId,
        String localId,
        Instant detectedAt,
        float[] embedding,
        float bestScore,
        String bestProfileId) {
}
