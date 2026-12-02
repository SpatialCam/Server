package com.spatialcam.server.web;

import com.spatialcam.server.common.ConflictException;
import com.spatialcam.server.common.InvalidRequestException;
import com.spatialcam.server.common.NotFoundException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/**
 * 업무 예외 → HTTP 상태 + RFC 9457 ProblemDetail JSON ({"status":409,"detail":"..."}).
 *
 * <p>예외 → 상태 코드 대응은 여기 한 곳에만 있다. 업무 계층은 "무엇이 잘못됐나"만 말하고,
 * 그것을 HTTP 로 어떻게 표현할지는 웹 계층이 정한다 (의존 방향: web → common, 역방향 없음).
 */
@RestControllerAdvice
public class ApiExceptionHandler {

    @ExceptionHandler(InvalidRequestException.class)
    ResponseEntity<ProblemDetail> invalid(InvalidRequestException e) {
        return problem(HttpStatus.BAD_REQUEST, e);
    }

    @ExceptionHandler(NotFoundException.class)
    ResponseEntity<ProblemDetail> notFound(NotFoundException e) {
        return problem(HttpStatus.NOT_FOUND, e);
    }

    @ExceptionHandler(ConflictException.class)
    ResponseEntity<ProblemDetail> conflict(ConflictException e) {
        return problem(HttpStatus.CONFLICT, e);
    }

    /**
     * 깨진 JSON·모양이 다른 본문(배열 자리에 객체 등) → 다른 400 과 같은 ProblemDetail 모양(6-3 D 재검토 N-3). 상세는 고정 문구 —
     * 파서 메시지에는 입력 조각(검색어·설명 문장·이름)이 들어갈 수 있다(12절).
     */
    @ExceptionHandler(HttpMessageNotReadableException.class)
    ResponseEntity<ProblemDetail> unreadable(HttpMessageNotReadableException e) {
        return ResponseEntity.badRequest()
                .body(ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, "request body is not valid JSON of the expected shape"));
    }

    private static ResponseEntity<ProblemDetail> problem(HttpStatus status, RuntimeException e) {
        return ResponseEntity.status(status).body(ProblemDetail.forStatusAndDetail(status, e.getMessage()));
    }
}