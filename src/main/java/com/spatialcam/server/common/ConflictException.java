package com.spatialcam.server.common;

/**
 * 현재 상태와 충돌 (이미 다른 프로필에 묶인 Unknown 등) — 최신 상태를 다시 받아 재시도해야 한다.
 *
 * <p>업무 계층의 예외라 HTTP 를 모른다. 웹 계층({@code web.ApiExceptionHandler})이 409 로 바꾼다.
 */
public class ConflictException extends RuntimeException {

    public ConflictException(String message) {
        super(message);
    }
}