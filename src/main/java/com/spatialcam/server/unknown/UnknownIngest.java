package com.spatialcam.server.unknown;

import org.springframework.context.ApplicationEventPublisher;
import com.spatialcam.edge.event.v1.EventDTO;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

/**
 * 저장된 이벤트가 Unknown 감지면 후보 목록(unknowns)에 올린다.
 *
 * <p>events 와 unknowns 를 한 트랜잭션으로 묶지 않는다. 대신 <b>이벤트가 중복이어도 항상</b> unknowns 기록을
 * 시도한다 — events 만 커밋되고 서버가 죽어도, 엣지 재전송 때 unknowns 가 채워진다(둘 다 멱등 INSERT).
 * 그 사이 재전송이 영영 안 오는 경우는 기동 시 백필({@link UnknownBackfill})이 메운다.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class UnknownIngest {
    private final UnknownStore unknowns;
    private final UnknownNotifier notifier;
    private final SnapshotMaterializer snapshots;
    private final ApplicationEventPublisher events;

    /** 이벤트 행이 커밋된 후, ack 전에 호출. DB 예외는 그대로 던짐( -> UNAVAILABLE, 엣지 재시도) */
    public void onEventStored(EventDTO event){
        UnknownMapper.from(event).ifPresent(d ->{
            if(!unknowns.insertIfAbsent(d)){
                return;// 재전송 - 알림, 업로드는 최초 기록 때 이미 했다
            }
            log.info("unknown candidate recorded camera={} local_id={} event_id={} (embedding {}-d)",
                    d.cameraId(), d.localId(),d.eventId(),d.embedding().length);
            notifySafely(d);
            publishSafely(new UnknownEvents.Recorded(d.eventId(), d.cameraId()));
            snapshots.trigger(d.eventId());
        });
    }

    /**
     * 화면 갱신 신호. 이 경로는 트랜잭션이 없고(행은 이미 auto-commit) 구독자는 즉시 받는다 — 구독자는 전송을 별도
     * 스레드로 넘기고 바로 돌아오지만, 혹시 실패해도 ack 를 막지 않게 알림과 같은 규칙으로 감싼다.
     */
    private void publishSafely(Object event){
        try{
            events.publishEvent(event);
        }catch(RuntimeException e){
            log.warn("unknown change signal failed ({}): {}", event, e.toString());
        }
    }

    private void notifySafely(UnknownDetection d){
        try{
            notifier.newUnknown(d);
        }catch(RuntimeException e){
            // 알림은 부가 기능 - 실패가 이벤트 수신(ack)을 막으면 안 된다
            log.warn("unknown notification failed (event_id={}): {}", d.eventId(), e.toString());
        }
    }
}
