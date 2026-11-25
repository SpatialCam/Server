package com.spatialcam.server.unknown;

/**
 * Unknown 수신 경로가 발행하는 도메인 이벤트 (Spring ApplicationEvent 로 전달되는 순수 record).
 *
 * <p>이 패키지는 누가 듣는지(SSE 등 web 계층) 모른다 — 방향은 web → 업무 한 방향.
 * 내용 없이 식별자만 싣는다: 구독자는 이걸 "바뀌었다" 신호로만 쓰고, 내용은 REST 로 다시 받는다(notify-then-fetch).
 */
public final class UnknownEvents {

    private UnknownEvents() {
    }

    /** 새 후보가 처음 기록됐다 (재전송·백필에는 발행하지 않는다 — 알림 폭탄 방지, 알림 포트와 같은 규칙). */
    public record Recorded(String eventId, String cameraId) {
    }

    /** 후보의 스냅샷이 스토리지에 올라갔다 — 화면이 썸네일을 채우려면 다시 받아야 한다. */
    public record SnapshotStored(String eventId, String cameraId) {
    }
}
