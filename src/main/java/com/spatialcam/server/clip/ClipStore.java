package com.spatialcam.server.clip;

/**
 * 클립 메타 영속화 포트.
 */
public interface ClipStore {

    /**
     * event_id 기준 upsert. 재전송(같은 event_id)은 덮어쓴다. 클립 행과 연결({@link ClipRecord#extraEventIds()})은
     * 한 트랜잭션 — "클립 행이 있으면 그 헤더의 연결도 있다". 연결은 이번 목록으로 바뀐다(목록에 없는 옛 연결은 지운다).
     *
     * <p>반환 시점에 커밋 완료 — 호출자는 반환 직후 ack 를 보낸다.
     *
     * <p>기존 행의 카메라가 다르면 갱신하지 않고 {@link ClipOwnershipConflict} (연결도 쓰지 않는다 — 롤백).
     *
     * @return true = 새 행, false = 기존 행 갱신(재전송)
     */
    boolean upsert(ClipRecord clip);

    /**
     * 이 event_id 가 다른 카메라의 것인가 — 다른 카메라의 클립 행 또는 이벤트 행이 있다. 오브젝트를 올리기 <b>전에</b> 본다.
     * 동시에 들어온 경쟁은 {@link #upsert} 의 카메라 조건과 카메라별 오브젝트 키가 막는다.
     */
    boolean ownedByAnotherCamera(String eventId, String cameraId);
}