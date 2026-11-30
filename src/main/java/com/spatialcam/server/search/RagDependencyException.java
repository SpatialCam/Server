package com.spatialcam.server.search;

/**
 * 임베딩 서비스·Qdrant 호출 실패. <b>메시지에는 서비스·작업 이름과 HTTP 상태(또는 I/O 예외 클래스명)만</b> 넣는다:
 * 요청 본문(이벤트 문장·검색어 — 사람 이름 포함)과 API key 는 넣지 않는다. 임베딩 서비스의 검증 오류(422)는 입력 문장을
 * 응답에 되돌려 주므로 응답 본문도 넣지 않는다(rag_design 12절). 같은 이유로 원인 예외를 붙이지 않는다 — 클라이언트
 * 라이브러리 예외의 메시지에는 응답 본문이 들어갈 수 있다.
 *
 * <p>이 메시지는 그대로 event_index.last_error 에 기록해도 되는 수준이다.
 */
public class RagDependencyException extends RuntimeException {

    private final String service;
    private final String operation;
    private final Integer status;

    public RagDependencyException(String service, String operation, Integer status, String detail) {
        super(service + " " + operation + " failed: " + (status != null ? "HTTP " + status : detail));
        this.service = service;
        this.operation = operation;
        this.status = status;
    }

    /** "embedding" 또는 "qdrant". */
    public String service() {
        return service;
    }

    /** 엔드포인트 이름 (예: "upsert", "embed-text"). */
    public String operation() {
        return operation;
    }

    /** HTTP 상태. 연결 실패·timeout·응답 해석 실패면 null. */
    public Integer status() {
        return status;
    }

    /**
     * Qdrant 에 그 포인트가 없다(update_vectors 등). 장부의 "포인트 있음" 이 Qdrant 와 어긋난 상황(볼륨 유실·재구축·숨김
     * 해제) — 인덱싱 워커는 {@link EventIndexStore#resetPoint} 후 upsert 로 다시 만든다. 그냥 실패로 두면 무한 backoff.
     * 컬렉션·alias 가 없는 404 는 이 예외가 아니다(포인트를 리셋해도 고쳐지지 않는다).
     */
    public static class PointNotFound extends RagDependencyException {

        public PointNotFound(String operation) {
            super("qdrant", operation, 404, null);
        }
    }
}
