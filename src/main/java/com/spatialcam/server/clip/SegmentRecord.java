package com.spatialcam.server.clip;

import java.util.List;

/**
 * 연속 녹화 조각 1개(V21). 수신 검증을 통과한 값만 담는다.
 *
 * @param segmentEnd proto SegmentEnd 값 — 1 CONTINUES, 2 RUN_END, 3 INTERRUPTED(UNSPECIFIED·모르는 값은 수신 단계에서 1 로)
 * @param episodeIds 조각에 적힌 체류(공백·중복 제거, 최대 {@link SegmentIngest#MAX_EPISODE_IDS}개)
 */
public record SegmentRecord(String cameraId, String runId, int segmentIndex, long startWallMs, long endWallMs,
                            int segmentEnd, String contentType, int initSize, long totalBytes, boolean truncated,
                            String objectKey, List<String> episodeIds) {

    public static final int CONTINUES = 1;
    public static final int RUN_END = 2;
    public static final int INTERRUPTED = 3;
}
