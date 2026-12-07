package com.spatialcam.server.event;

import java.util.List;

/**
 * 이벤트가 지워졌다(사용자 삭제, 또는 삭제와 겹친 재전송의 보정). 삭제 트랜잭션 안에서 발행하고, 듣는 쪽은 커밋 뒤에 받는다.
 *
 * @param eventIds 이번에 지워진 이벤트 전부 — 요청한 것 + 같은 체류의 시작·종료 + 그 체류 카드로 접혀 있던 도착(Transit SETTLED)
 */
public record EventsDeleted(String cameraId, List<String> eventIds) {

    public EventsDeleted {
        eventIds = List.copyOf(eventIds);
    }
}
