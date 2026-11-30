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

    /** 실패가 어디서 났는가 — 인덱싱 워커가 "서비스 장애" 와 "이 이벤트 탓" 을 가르는 입력({@link IndexingFailures}). */
    public enum Reason {
        /** 응답은 왔고 HTTP 오류 상태. {@link #status()} 에 값이 있다. */
        HTTP_STATUS,
        /** 연결 실패·timeout 등 응답을 못 받음. */
        IO,
        /** 응답은 왔는데 기대한 모양이 아님(JSON 아님, 벡터 수·차원 불일치 등). */
        MALFORMED
    }

    private final String service;
    private final String operation;
    private final Integer status;
    private final Reason reason;

    /** HTTP 오류 상태. */
    public RagDependencyException(String service, String operation, int status) {
        this(service, operation, Reason.HTTP_STATUS, status, null);
    }

    /** 응답 없음(IO) 또는 해석 실패(MALFORMED). detail 은 예외 클래스명 등 — 본문 금지. */
    public RagDependencyException(String service, String operation, Reason reason, String detail) {
        this(service, operation, reason, null, detail);
    }

    private RagDependencyException(String service, String operation, Reason reason, Integer status, String detail) {
        super(service + " " + operation + " failed: " + (status != null ? "HTTP " + status : detail));
        this.service = service;
        this.operation = operation;
        this.status = status;
        this.reason = reason;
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

    public Reason reason() {
        return reason;
    }

    /**
     * Qdrant 에 그 포인트가 없다(update_vectors 등). 장부의 "포인트 있음" 이 Qdrant 와 어긋난 상황(볼륨 유실·재구축·숨김
     * 해제) — 인덱싱 워커는 {@link EventIndexStore#resetPoint} 후 upsert 로 다시 만든다. 그냥 실패로 두면 무한 backoff.
     * 컬렉션·alias 가 없는 404 는 이 예외가 아니다(포인트를 리셋해도 고쳐지지 않는다).
     */
    public static class PointNotFound extends RagDependencyException {

        public PointNotFound(String operation) {
            super("qdrant", operation, 404);
        }
    }
}
