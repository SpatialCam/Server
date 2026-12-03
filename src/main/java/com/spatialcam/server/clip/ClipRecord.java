package com.spatialcam.server.clip;

import java.time.Instant;
import java.util.List;

/**
 * clips 테이블 1행. 시각·해상도는 엣지가 비워 보낸 경우(0) null.
 *
 * @param keyframeKey 대표 프레임 JPEG 의 오브젝트 키. 이번 전송에 없었으면 null (기존 값 유지)
 * @param extraEventIds 이 클립을 함께 쓰는 다른 이벤트(V17 clip_event_links). 정리된 값 — 공백·대표 event_id·중복 없음.
 *                      재전송마다 이 목록이 그 클립의 연결 전체가 된다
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
        String keyframeKey,
        List<String> extraEventIds) {

    public ClipRecord {
        extraEventIds = extraEventIds == null ? List.of() : List.copyOf(extraEventIds);
    }

    /** 연결 없는 클립(병합을 끈 엣지·병합 이전 엣지). */
    public ClipRecord(String eventId, String cameraId, String objectKey, String contentType, long sizeBytes,
                      Instant startTime, Instant endTime, Instant eventTime, Integer width, Integer height, Integer fps,
                      boolean truncated, String keyframeKey) {
        this(eventId, cameraId, objectKey, contentType, sizeBytes, startTime, endTime, eventTime, width, height, fps,
                truncated, keyframeKey, List.of());
    }
}