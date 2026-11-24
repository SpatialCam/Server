package com.spatialcam.server.common;

/**
 * 요청한 대상이 없다 (또는 삭제됐다).
 *
 * <p>업무 계층의 예외라 HTTP 를 모른다. 웹 계층({@code web.ApiExceptionHandler})이 404 로 바꾼다.
 */
public class NotFoundException extends RuntimeException {

    public NotFoundException(String message) {
        super(message);
    }
}