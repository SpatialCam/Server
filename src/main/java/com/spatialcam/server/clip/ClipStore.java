package com.spatialcam.server.clip;

/**
 * 클립 메타 영속화 포트.
 */
public interface ClipStore {

    /**
     * event_id 기준 upsert. 재전송(같은 event_id)은 덮어쓴다.
     *
     * <p>반환 시점에 커밋 완료 — 호출자는 반환 직후 ack 를 보낸다.
     *
     * @return true = 새 행, false = 기존 행 갱신(재전송)
     */
    boolean upsert(ClipRecord clip);
}