package com.spatialcam.server.common;

/**
 * 현재 상태와 충돌 (이미 다른 프로필에 묶인 Unknown 등) — 최신 상태를 다시 받아 재시도해야 한다.
 *
 * <p>업무 계층의 예외라 HTTP 를 모른다. 웹 계층({@code web.ApiExceptionHandler})이 409 로 바꾼다.
 * 화면이 같은 409 의 여러 뜻을 나눠 보여야 하면 {@code reason}(짧은 kebab-case 코드)을 싣는다 — 웹 계층이 ProblemDetail type
 * {@code urn:spatialcam:problem:<reason>} 으로 낸다. 없으면 type 없음(기존 응답).
 */
public class ConflictException extends RuntimeException {

    private final String reason;

    public ConflictException(String message) {
        this(message, null);
    }

    public ConflictException(String message, String reason) {
        super(message);
        this.reason = reason;
    }

    /** @return 뜻을 나누는 코드, 없으면 null */
    public String reason() {
        return reason;
    }
}