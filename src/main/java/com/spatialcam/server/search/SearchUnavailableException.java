package com.spatialcam.server.search;

/**
 * 검색을 할 수 없는 상태 → 503 (결정 B). 대시보드는 사용자에게 이 상태를 보여 주지 않고 검색 UI 를 숨기므로, 두 경우를
 * 응답의 type 으로 구분할 수 있어야 한다. detail 은 운영·로그용으로 간결하게(사용자 문구 아님), 질의 내용은 넣지 않는다.
 */
public class SearchUnavailableException extends RuntimeException {

    public enum Kind {
        /** 꺼져 있음 — 설정(rag.enabled=false) 또는 RAG 비활성(차원 불일치 포기). 운영자가 고치기 전엔 그대로. */
        DISABLED,
        /** 일시적 — 인덱스 준비 중, 임베딩·Qdrant 장애. 나중에 다시 될 수 있다. */
        UNAVAILABLE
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
