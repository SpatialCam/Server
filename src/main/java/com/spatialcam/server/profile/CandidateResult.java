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
     * 엣지가 "가장 비슷했지만 임계 미달" 이라고 보낸 후보. 엣지가 로컬 id(unknown-N)로 보냈어도 그 로컬 id 가 이미 등록된
     * 사람에 묶여 있으면 서버가 그 사람으로 풀어서 준다 (피드의 사람 이름과 같은 규칙).
     *
     * @param profileId 풀렸으면 서버 프로필 id. 못 풀었으면 엣지가 보낸 id 그대로(= localId)
     * @param name      등록된 사람 이름. 아직 이름 없는 로컬 id 이거나 삭제된 프로필이면 null
     * @param localId   엣지가 로컬 id 로 보냈으면 그 id(풀렸든 아니든). 서버 프로필 id 로 직접 보냈으면 null
     */
    public record Suggestion(String profileId, String name, String localId, float score) {
    }
}