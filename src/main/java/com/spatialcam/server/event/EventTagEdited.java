package com.spatialcam.server.event;

/**
 * 이벤트 설명이 수정됐다(또는 되돌렸다) — 커밋된 뒤에만 받는다(@TransactionalEventListener AFTER_COMMIT). RAG 워커가 깨어 그
 * 이벤트를 다시 렌더링·재임베딩한다. 문장 원문은 싣지 않는다.
 */
public record EventTagEdited(String eventId) {
}
