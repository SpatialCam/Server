package com.spatialcam.server.event;

import java.time.Instant;
import java.util.List;

/**
 * events 테이블 1행 (+ event_participants 의 동반 대상). proto 타입(EventDTO)과 저장소 사이의 경계 —
 * EventStore 는 생성 코드에 의존하지 않는다.
 *
 * @param box         x, y, w, h (원본 프레임 px). box 미설정이면 null
 * @param frameWidth  이벤트를 판정한 원본 프레임 폭 px (box 좌표계). 모르면(wire 0) null
 * @param frameHeight 같은 프레임 높이 px. 모르면(wire 0) null
 * @param payloadJson oneof 내용 JSON. 미설정/서버가 모르는 payload 면 null
 * @param raw         EventDTO 원본 직렬화 바이트 (모르는 필드까지 보존)
 * @param present     장면 동반 대상 (EventDTO.present, 주체 제외, 엣지 순서). 비어 있음 = 없음 또는 구 엣지
 */
public record EventRecord (
    String eventId,
    String cameraId,
    int type,
    int trackId,
    int classId,
    int[] box,
    Integer frameWidth,
    Integer frameHeight,
    String semanticTag,
    String profileId,
    boolean profileKnown,
    String payloadJson,
    Instant wallTime,
    byte[] raw,
    List<Participant> present){

    public EventRecord {
        present = present == null ? List.of() : List.copyOf(present);
    }

    /**
     * 장면의 대상 1개 (EventDTO.SceneObject). 주체와 같은 의미의 필드만.
     *
     * @param box       x, y, w, h (EventDTO.box 와 같은 좌표계). 미설정이면 null
     * @param profileId 엣지가 보낸 그대로, 빈 값이면 null
     */
    public record Participant(int trackId, int classId, int[] box, String profileId, boolean profileKnown) {
    }
}
