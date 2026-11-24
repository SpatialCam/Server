package com.spatialcam.server.profile;

import java.time.Instant;

/**
 * 프로필 API 가 보는 unknowns 행.
 *
 * @param embedding     목록 조회에서는 읽지 않아 길이 0 (512-d × N 건을 응답에 실을 이유가 없다)
 * @param bestProfileId 엣지가 "가장 가까웠지만 임계 미달" 이라고 보낸 후보 id. 없으면 null
 * @param profileId     이미 연결된 프로필. 미등록이면 null
 */
public record UnknownCandidate (
        String eventId,
        String cameraId,
        String localId,
        Instant detectedAt,
        String snapshotKey,
        float[] embedding,
        float bestScore,
        String bestProfileId,
        String profileId){
}
