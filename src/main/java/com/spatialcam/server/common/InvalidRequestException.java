package com.spatialcam.server.common;

/**
 * 요청 자체가 규칙 위반 (빈 이름, 다른 카메라 섞음 등) — 같은 요청을 다시 보내도 안 된다.
 *
 * <p>업무 계층의 예외라 HTTP 를 모른다. 웹 계층({@code web.ApiExceptionHandler})이 400 으로 바꾼다.
 * RuntimeException 이어야 {@code @Transactional} 이 롤백한다(checked 예외는 기본적으로 커밋).
 */
public class InvalidRequestException extends RuntimeException {

    public InvalidRequestException(String message) {
        super(message);
    }
}