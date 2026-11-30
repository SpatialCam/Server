package com.spatialcam.server.event;

/**
 * 이벤트 영속화 포트. gRPC 어댑터는 이 인터페이스에만 의존한다
 */
public interface EventStore {

    /**
     * event_id 가 없을 때만 저장한다. 이벤트와 그 장면의 대상들(주체 + 동반, event_participants)은 함께 저장되거나
     * 함께 저장되지 않는다.
     *
     * 반환 시점에 저장은 커밋 완료 상태여야 한다 - 호출자는 반환 직후 ack를 보낸다
     *
     * @return true = 새로 저장, false = 이미 있던 event_id (중복 재전송)
     * @throws org.springframework.dao.DataAccessException 저장소 장애
     */
    boolean saveIfAbsent(EventRecord event);
}
