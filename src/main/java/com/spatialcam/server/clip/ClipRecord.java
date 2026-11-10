package com.spatialcam.server.clip;

import java.time.Instant;

/**
 * clips 테이블 1행. 시각·해상도는 엣지가 비워 보낸 경우(0) null.
 *
 * @param keyframeKey 대표 프레임 JPEG 의 오브젝트 키. 이번 전송에 없었으면 null (기존 값 유지)
 */
public record ClipRecord(
        String eventId,
        String cameraId,
        String objectKey,
        String contentType,
        long sizeBytes,
        Instant startTime,
        Instant endTime,
        Instant eventTime,
        Integer width,
        Integer height,
        Integer fps,
        boolean truncated,
        String keyframeKey) {
}