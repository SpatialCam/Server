package com.spatialcam.server.search;

/**
 * 검색을 할 수 없는 상태 → 503 (결정 B). 대시보드는 사용자에게 이 상태를 보여 주지 않고 검색 UI 를 숨기므로, 두 경우를
 * 응답의 type 으로 구분할 수 있어야 한다. detail 은 운영·로그용으로 간결하게(사용자 문구 아님), 질의 내용은 넣지 않는다.
 */
public class SearchUnavailableException extends RuntimeException {

    public enum Kind {
        /** 꺼져 있음 — rag.enabled=false 일 때만. */
        DISABLED,
        /** 이 요청만 실패 — 의미 검색의 임베딩·Qdrant 호출 실패(장애, 컬렉션 준비 전, 차원 불일치). 다음 요청은 다시 시도한다. */
        UNAVAILABLE,
        /**
         * 이 요청만 거절 — 질의 임베딩 자리가 모두 차 있음({@link QueryGate}). 응답은 UNAVAILABLE 과 같은 type·문구에
         * Retry-After 만 더한다(대시보드는 같은 "잠시 후 다시" 처리). 서버 로그로만 구분한다.
         */
        BUSY
    }

    private final Kind kind;

    public SearchUnavailableException(Kind kind, String detail) {
        super(detail);
        this.kind = kind;
    }

    public Kind kind() {
        return kind;
    }
}
