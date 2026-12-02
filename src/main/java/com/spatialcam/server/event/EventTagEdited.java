package com.spatialcam.server.event;

/**
 * 이벤트 설명이 수정됐다(또는 프로필 삭제의 이름 정리로 수정본이 지워졌다) — 커밋된 뒤에만 받는다(@TransactionalEventListener AFTER_COMMIT). RAG 워커가 깨어 그
 * 이벤트를 다시 렌더링·재임베딩하고, SSE 가 카메라 주인에게 event.updated 를 보낸다(다른 기기의 피드도 새 문장으로). 문장 원문은
 * 싣지 않는다.
 *
 * @param cameraId 그 이벤트의 카메라 — SSE 가 주인을 찾는 키(ClipStored 와 같은 모양)
 */
public record EventTagEdited(String eventId, String cameraId) {
}
