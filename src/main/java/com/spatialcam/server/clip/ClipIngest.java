package com.spatialcam.server.clip;

import java.nio.file.Path;
import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;

import com.spatialcam.edge.event.v1.ClipHeader;
import com.spatialcam.server.storage.ObjectStorage;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * 검증이 끝난 클립 1개를 저장한다: 소유 확인 → 오브젝트 → 메타 행 순서.
 *
 * <p><b>오브젝트 키</b>: clips/&lt;camera_id&gt;/&lt;event_id&gt;.&lt;ext&gt;, keyframes/&lt;camera_id&gt;/&lt;event_id&gt;.jpg (12-03 —
 * 카메라 격리). 그 전에 저장된 행은 옛 키(clips/&lt;event_id&gt;…)를 그대로 가리킨다(행에 키가 저장돼 있어 읽기는 무관).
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
     * @return true = 최초 수신, false = 재전송(또는 지운 이벤트의 클립이라 저장하지 않음)
     */
    public boolean commit(ClipHeader header, Path staged) {
        return store(header, staged) == ClipStore.Saved.FIRST;
    }

    /** {@link #commit} 과 같되 "지운 이벤트의 클립이라 저장하지 않음" 을 구분해 돌려준다(지표·로그용). */
    public ClipStore.Saved store(ClipHeader header, Path staged) {
        String eventId = header.getEventId();
        String contentType = header.getContentType().isBlank()
                ? "application/octet-stream" : header.getContentType();

        String cameraId = header.getCameraId();
        // 남의 event_id 면 오브젝트를 올리기 전에 거부(사용자 격리 — ClipOwnershipConflict 설명)
        if (clips.ownedByAnotherCamera(eventId, cameraId)) {
            throw new ClipOwnershipConflict(eventId, cameraId);
        }

        // 이 클립을 쓰는 이벤트(대표·연결)를 사용자가 모두 지웠으면 올리지 않고 받은 것으로 끝낸다(재전송마다 업로드하지 않게).
        // 잠금 없는 사전 확인이다 — 이 뒤에 삭제가 끼어드는 경우는 clips.save 가 잠금 안에서 다시 확인해 처리한다.
        if (clips.allDeleted(eventId, cameraId, extraEventIds(header))) {
            log.info("clip event_id={} belongs to deleted event(s) -> ack without storing", eventId);
            return ClipStore.Saved.DELETED;
        }

        // 키에 카메라를 넣는다: 위 검사와 행 저장 사이에 다른 카메라가 같은 id 로 들어와도 남의 오브젝트를 덮어쓰지 못하게.
        // (camera_id 는 '/' 를 포함할 수 없다 — CameraService.CAMERA_ID. 인증을 끈 개발 모드만 대비해 바꿔 둔다)
        String prefix = cameraId.replace('/', '_') + "/" + eventId;
        String objectKey = "clips/" + prefix + extensionOf(contentType);
        storage.put(objectKey, staged, contentType);

        String keyframeKey = null;
        if (!header.getKeyframeJpeg().isEmpty()) {
            keyframeKey = "keyframes/" + prefix + ".jpg";
            storage.put(keyframeKey, header.getKeyframeJpeg().toByteArray(), "image/jpeg");
        }

        ClipStore.Saved saved = clips.save(new ClipRecord(
                eventId,
                cameraId,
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
                keyframeKey,
                extraEventIds(header)));
        if (saved == ClipStore.Saved.DELETED) {
            // 올리는 사이에 삭제가 끝났다 — 행은 없고 오브젝트는 삭제 대기열에 있다. 신호도 내지 않는다
            log.info("clip event_id={} was deleted while uploading -> ack, objects queued for deletion", eventId);
            return saved;
        }
        // 피드가 재생 링크를 채우게 신호 (행 저장 = 커밋 뒤). 부가 기능이라 실패해도 ack 를 막지 않는다.
        // 연결된 이벤트도 이 클립으로 재생 링크가 생겼으니 각각 알린다(메타가 아직 없으면 받는 쪽이 아무것도 못 찾을 뿐 — 무해)
        signal(eventId, header.getCameraId());
        for (String linked : extraEventIds(header)) {
            signal(linked, header.getCameraId());
        }
        // 대표 프레임이 생겼다 → 같은 체류의 다른 카드(포스터)도 알린다. 체류인지는 받는 쪽이 수신 경로 밖에서 본다.
        // 병합 클립의 extra 이벤트는 포스터 대상이 아니다(포스터는 STARTED 이벤트 자기 클립만 — 문서화된 한계)
        if (keyframeKey != null) {
            publishSafely(new StayFrameStored(eventId, cameraId), eventId);
        }
        return saved;
    }

    /**
     * 연결할 이벤트 — 엣지는 공백·대표 event_id·중복을 넣지 않는다(proto 계약)지만, 들어와도 거부하지 않고 걸러 낸다
     * (클립을 거부하면 대표 이벤트의 클립까지 잃는다). 순서는 헤더 순서 그대로.
     */
    static List<String> extraEventIds(ClipHeader header) {
        Set<String> ids = new LinkedHashSet<>();
        for (String id : header.getExtraEventIdsList()) {
            if (!id.isBlank() && !id.equals(header.getEventId())) {
                ids.add(id);
            }
        }
        return List.copyOf(ids);
    }

    private void signal(String eventId, String cameraId) {
        publishSafely(new ClipStored(eventId, cameraId), eventId);
    }

    private void publishSafely(Object event, String eventId) {
        try {
            events.publishEvent(event);
        } catch (RuntimeException e) {
            log.warn("clip change signal failed (event_id={}): {}", eventId, e.toString());
        }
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