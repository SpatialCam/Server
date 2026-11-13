package com.spatialcam.server.unknown;

/**
 * "새로운 사람 탐지" 알림 포트 (SRS REQ-02 4단계, 설계문서 NotificationService).
 *
 * <p>지금은 로그 구현만 있다. 웹 대시보드(4d)의 SSE, 이후 Web Push / FCM 은 이 인터페이스의 구현으로 붙는다.
 * 알림 실패가 수신을 막으면 안 되므로 구현은 예외를 던지지 않는다.
 */
public interface UnknownNotifier {
     /** 같은 감지(event_id)에 대해 최초 기록 시 한 번만 호출된다. 이 기능 이전 감지의 백필에는 호출되지 않는다. */
     void newUnknown(UnknownDetection detection);
}
