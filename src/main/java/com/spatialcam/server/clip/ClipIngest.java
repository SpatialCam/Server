package com.spatialcam.server.clip;

import java.nio.file.Path;
import java.time.Instant;

import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;

import com.spatialcam.edge.event.v1.ClipHeader;
import com.spatialcam.server.storage.ObjectStorage;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * 검증이 끝난 클립 1개를 저장한다: 오브젝트 → 메타 행 순서.
 *
 * <p><b>순서가 불변식을 만든다</b>: 행은 오브젝트 업로드가 끝난 뒤에만 생기므로
 * "clips 행이 있으면 오브젝트도 있다" 가 항상 성립한다. 업로드 후 행 저장이 실패하면
 * 오브젝트만 남지만, 엣지가 재전송하면 같은 키로 덮어쓰므로 무해하다.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ClipIngest {

    private final ObjectStorage storage;
    private final ClipStore clips;
    private final ApplicationEventPublisher events;

    /**
     * @param header 엣지가 보낸 헤더 (event_id 비어 있지 않음, total_bytes = 파일 크기 검증 완료)
     * @param staged 수신 완료된 임시 파일
     * @return true = 최초 수신, false = 재전송
     */
    public boolean commit(ClipHeader header, Path staged) {
        String eventId = header.getEventId();
        String contentType = header.getContentType().isBlank()
                ? "application/octet-stream" : header.getContentType();

        String objectKey = "clips/" + eventId + extensionOf(contentType);
        storage.put(objectKey, staged, contentType);

        String keyframeKey = null;
        if (!header.getKeyframeJpeg().isEmpty()) {
            keyframeKey = "keyframes/" + eventId + ".jpg";
            storage.put(keyframeKey, header.getKeyframeJpeg().toByteArray(), "image/jpeg");
        }

        boolean first = clips.upsert(new ClipRecord(
                eventId,
                header.getCameraId(),
                objectKey,
                contentType,
                header.getTotalBytes(),
                instantOrNull(header.getStartWallMs()),
                instantOrNull(header.getEndWallMs()),
                instantOrNull(header.getEventWallMs()),
                positiveOrNull(header.getWidth()),
                positiveOrNull(header.getHeight()),
                positiveOrNull(header.getFps()),
                header.getTruncated(),
                keyframeKey));
        // 피드가 재생 링크를 채우게 신호 (행 저장 = 커밋 뒤). 부가 기능이라 실패해도 ack 를 막지 않는다
        try {
            events.publishEvent(new ClipStored(eventId, header.getCameraId()));
        } catch (RuntimeException e) {
            log.warn("clip change signal failed (event_id={}): {}", eventId, e.toString());
        }
        return first;
    }

    /** 키 확장자. 모르는 형식도 거부하지 않는다 (content_type 을 문자열로 둔 proto 의도). */
    static String extensionOf(String contentType) {
        return switch (contentType) {
            case "video/mp4" -> ".mp4";
            case "video/h264" -> ".h264";
            default -> ".bin";
        };
    }

    private static Instant instantOrNull(long epochMs) {
        return epochMs > 0 ? Instant.ofEpochMilli(epochMs) : null;
    }

    private static Integer positiveOrNull(int v) {
        return v > 0 ? v : null;
    }
}