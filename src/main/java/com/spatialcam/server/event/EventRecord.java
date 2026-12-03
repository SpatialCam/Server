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
 * @param places      주체의 가구·고정물 기준 위치 (EventDTO.places, 엣지 순서, 매퍼가 거른 뒤 최대 4). 비어 있음 = 없음 또는 구 엣지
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
    List<Participant> present,
    List<Place> places,
    Long judgedWallMs){

    public EventRecord {
        present = present == null ? List.of() : List.copyOf(present);
        places = places == null ? List.of() : List.copyOf(places);
    }

    /** 가구 위치 없이 — 기존 호출(테스트·구 경로)용. */
    public EventRecord(String eventId, String cameraId, int type, int trackId, int classId, int[] box,
                       Integer frameWidth, Integer frameHeight, String semanticTag, String profileId,
                       boolean profileKnown, String payloadJson, Instant wallTime, byte[] raw, List<Participant> present) {
        this(eventId, cameraId, type, trackId, classId, box, frameWidth, frameHeight, semanticTag, profileId,
                profileKnown, payloadJson, wallTime, raw, present, List.of(), null);
    }

    /** 판정 시각 없이(null = 모름 → 읽는 쪽이 wall_time 으로 후퇴) — 기존 호출(테스트·구 경로)용. */
    public EventRecord(String eventId, String cameraId, int type, int trackId, int classId, int[] box,
                       Integer frameWidth, Integer frameHeight, String semanticTag, String profileId,
                       boolean profileKnown, String payloadJson, Instant wallTime, byte[] raw, List<Participant> present,
                       List<Place> places) {
        this(eventId, cameraId, type, trackId, classId, box, frameWidth, frameHeight, semanticTag, profileId,
                profileKnown, payloadJson, wallTime, raw, present, places, null);
    }

    /**
     * 장면의 대상 1개 (EventDTO.SceneObject). 주체와 같은 의미의 필드만.
     *
     * @param box       x, y, w, h (EventDTO.box 와 같은 좌표계). 미설정이면 null
     * @param profileId 엣지가 보낸 그대로, 빈 값이면 null
     */
    public record Participant(int trackId, int classId, int[] box, String profileId, boolean profileKnown) {
    }

    /**
     * 가구·고정물 하나와 주체의 관계 (EventDTO.PlaceObject).
     *
     * @param classId  COCO id (서버가 모르는 값도 그대로)
     * @param box      가구 박스 x, y, w, h (EventDTO.box 와 같은 좌표계). 없거나 폭·높이 0 이면 null
     * @param relation proto PlaceRelation 원래 숫자(1 ON, 2 IN_FRONT, 그 밖 = 서버가 모름). 0(UNSPECIFIED)은 여기 오지 않는다
     */
    public record Place(int classId, int[] box, int relation) {
    }
}
