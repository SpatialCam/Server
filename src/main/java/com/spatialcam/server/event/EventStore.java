package com.spatialcam.server.event;

/**
 * 이벤트 영속화 포트. gRPC 어댑터는 이 인터페이스에만 의존한다
 */
public interface EventStore {

    /**
     * event_id 가 없을 때만 저장한다. 이벤트와 그 장면의 대상들(주체 + 동반, event_participants), 가구 위치(event_places)는
     * 함께 저장되거나 함께 저장되지 않는다.
     *
     * <p><b>입력 계약</b>: {@link EventRecord#places()} 는 {@link EventMapper} 가 거른 값이어야 한다 — 최대
     * {@link EventMapper#MAX_PLACES}개, relation &gt; 0(UNSPECIFIED 아님)·smallint 범위, class_id ≥ 0, box 는 null 이거나 폭·높이
     * &gt; 0. 어기면 표의 CHECK 가 막아 <b>이벤트까지</b> 저장되지 않는다(예외) — 수신 경로는 매퍼를 거치므로 일어나지 않고,
     * 다른 호출자(테스트·이관 도구)가 지킬 책임이다. 레코드 생성자에서 막지 않는 이유: 이 계약을 DB 가 원자적으로 지키는지
     * 테스트가 확인할 수 있어야 하고, 매퍼 하나가 관문이면 충분하다.
     *
     * 반환 시점에 저장은 커밋 완료 상태여야 한다 - 호출자는 반환 직후 ack를 보낸다
     *
     * @return true = 새로 저장, false = 이미 있던 event_id (중복 재전송)
     * @throws org.springframework.dao.DataAccessException 저장소 장애
     */
    boolean saveIfAbsent(EventRecord event);

    /**
     * 저장된 이벤트의 카메라. 중복(saveIfAbsent = false)이 같은 카메라의 재전송인지, 다른 카메라가 같은 event_id 를 쓴 것인지
     * 가르는 데 쓴다(사용자 격리, 12-03).
     */
    java.util.Optional<String> cameraOf(String eventId);
}
