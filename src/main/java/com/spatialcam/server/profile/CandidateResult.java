package com.spatialcam.server.profile;

import java.time.Instant;

/**
 * 등록 화면의 후보 1건: 아직 이름이 없는 Unknown + 엣지가 보낸 "혹시 이 사람?" 제안.
 *
 * @param snapshotUrl presigned URL. 스냅샷이 아직 업로드 전이거나 없으면 null
 * @param suggestion  엣지가 비교 후보를 보내지 않았으면 null
 */
public record CandidateResult(
        String eventId,
        String cameraId,
        String localId,
        Instant detectedAt,
        String snapshotUrl,
        Suggestion suggestion) {

    /**
     * 엣지가 "가장 비슷했지만 임계 미달" 이라고 보낸 후보.
     *
     * @param name 서버에 등록된 프로필이면 이름. 엣지 로컬 id(다른 unknown-N)거나 삭제된 프로필이면 null
     */
    public record Suggestion(String profileId, String name, float score) {
    }
}