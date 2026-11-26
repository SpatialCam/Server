package com.spatialcam.server.clip;

/**
 * 이벤트의 클립이 저장됐다(최초 또는 재전송으로 덮어씀). 클립은 보통 메타보다 늦게 오므로, 피드가 재생 링크를 채우려면
 * 이 신호를 받고 다시 조회해야 한다. 오브젝트 업로드 → 행 저장이 끝난 뒤에 발행된다.
 */
public record ClipStored(String eventId, String cameraId) {
}
