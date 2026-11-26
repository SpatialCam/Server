package com.spatialcam.server.event;

/**
 * 새 이벤트가 처음 저장됐다 (재전송에는 발행하지 않는다). 행은 이미 auto-commit 됐다.
 * 구독자(SSE)는 이걸 "피드에 새 항목" 신호로만 쓰고, 내용은 REST(GET /api/events)로 다시 받는다.
 *
 * @param type EventType 숫자 (서버가 모르는 값일 수 있다)
 */
public record EventRecorded(String eventId, String cameraId, int type) {
}
