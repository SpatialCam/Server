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
     * @return true = 새 행, false = 기존 행 갱신(재전송)
     */
    boolean upsert(ClipRecord clip);
}