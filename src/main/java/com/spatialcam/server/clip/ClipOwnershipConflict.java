package com.spatialcam.server.clip;

/**
 * 이 event_id 는 다른 카메라의 것이다(그 카메라의 이벤트 행이나 클립 행이 이미 있다). event_id 는 엣지가 정하는 문자열이라
 * 다른 카메라 기기가 남의 id 로 클립을 보내 남의 클립을 덮어쓰거나 남의 이벤트에 영상을 붙이지 못하게 거부한다 → PERMISSION_DENIED
 * (엣지는 그 클립만 dead-letter). 정상 엣지는 event_id 앞에 자기 camera_id 를 붙이므로(proto 형식) 정상 경로에서는 나지 않는다.
 */
public class ClipOwnershipConflict extends RuntimeException {

    public ClipOwnershipConflict(String eventId, String cameraId) {
        super("event_id " + eventId + " belongs to another camera (sender camera " + cameraId + ")");
    }
}
