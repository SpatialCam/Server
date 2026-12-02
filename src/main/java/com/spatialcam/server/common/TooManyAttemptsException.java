package com.spatialcam.server.common;

/**
 * 실패한 시도가 한도에 닿아 잠긴 상태(로그인·비밀번호 찾기·카메라 등록) → 429 + Retry-After. 메시지는 고정 문구 — 어느 카운터에
 * 걸렸는지, 계정·카메라가 있는지는 응답에 드러내지 않는다.
 */
public class TooManyAttemptsException extends RuntimeException {

    public static final String DETAIL = "too many attempts, try again later";

    private final long retryAfterSeconds;

    public TooManyAttemptsException(long retryAfterSeconds) {
        super(DETAIL);
        this.retryAfterSeconds = retryAfterSeconds;
    }

    /** 남은 잠금 시간(초, 올림, 1 이상). */
    public long retryAfterSeconds() {
        return retryAfterSeconds;
    }
}
