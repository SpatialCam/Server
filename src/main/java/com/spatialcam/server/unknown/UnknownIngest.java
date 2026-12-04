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
 *
 * <p><b>지운 사람의 늦게 도착한 감지</b>(사용자 결정 12-03): 같은 camera·local_id 의 최신 감지가 삭제된 프로필에 묶여 있으면
 * events.raw 의 사진·벡터({@link #withoutErasedFaceData}), unknowns.embedding, 사진 업로드를 저장하지 않는다
 * ({@link UnknownStore.Recorded#ERASED}).
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class UnknownIngest {
    private final UnknownStore unknowns;
    private final UnknownNotifier notifier;
    private final SnapshotMaterializer snapshots;
    private final ApplicationEventPublisher events;

    /**
     * 지운 사람의 늦게 도착한 감지(사용자 결정 12-03)면 얼굴 사진·Re-ID 벡터를 뺀 사본, 아니면 그대로. 이벤트를 <b>저장하기 전에</b>
     * 부른다 — events.raw 에 얼굴 데이터가 한 번도 들어가지 않게(V12: 프로필 삭제 = 얼굴 데이터 삭제와 같은 결과).
     * 판정 규칙은 {@link UnknownStore#erasedProfileFor}(같은 camera·local_id 의 최신 감지가 삭제된 프로필). DB 예외는 그대로 던진다.
     */
    public EventDTO withoutErasedFaceData(EventDTO received){
        EventDTO event = withoutScene(received);
        var detection = UnknownMapper.from(event);
        if(detection.isEmpty()){
            return event;
        }
        UnknownDetection d = detection.get();
        if(unknowns.erasedProfileFor(d.cameraId(), d.localId(), d.detectedAt()).isEmpty()){
            return event;
        }
        EventDTO.Builder b = event.toBuilder();
        b.getUnknownBuilder().clearSnapshotJpeg().clearEmbedding();
        return b.build();
    }

    /**
     * 장면 사진(UnknownData.scene_jpeg, proto aec3ea3)을 뺀다 — <b>S7 전 임시</b>. 계약: 서버는 이 사진을 object storage 로 옮기고
     * events.raw·DB 행에는 넣지 않는다(생체 특징정보 — 그 후보와 함께 지워야 한다). 보관·삭제가 생기기 전(S7)에는 받지만 버린다:
     * 이벤트는 거부하지 않고(계약: scene 때문에 거부 금지) 화면은 지금처럼 가까운 이벤트 대표 프레임으로 후퇴한다.
     */
    static EventDTO withoutScene(EventDTO event) {
        if (!event.hasUnknown() || event.getUnknown().getSceneJpeg().isEmpty()) {
            return event;
        }
        EventDTO.Builder b = event.toBuilder();
        b.getUnknownBuilder().clearSceneJpeg();
        return b.build();
    }

    /** 이벤트 행이 커밋된 후, ack 전에 호출. DB 예외는 그대로 던짐( -> UNAVAILABLE, 엣지 재시도) */
    public void onEventStored(EventDTO event){
        UnknownMapper.from(event).ifPresent(d ->{
            switch(unknowns.record(d)){
                case DUPLICATE -> {
                    // 재전송 - 알림, 업로드는 최초 기록 때 이미 했다
                }
                case ERASED -> {
                    // 지운 사람: 삭제된 프로필에 묶인 'deleted' 행만 남는다(사진 업로드·알림·후보 목록 없음). 판정과 저장 사이에 프로필이
                    // 지워진 경쟁이면 raw 에 얼굴 데이터가 들어갔을 수 있다 → 여기서 뺀다(멱등). 로그에는 id 만
                    unknowns.scrubRaw(d.eventId());
                    log.info("late detection of a deleted person camera={} local_id={} event_id={} -> face data not kept",
                            d.cameraId(), d.localId(), d.eventId());
                }
                case NEW -> {
                    log.info("unknown candidate recorded camera={} local_id={} event_id={} (embedding {}-d)",
                            d.cameraId(), d.localId(),d.eventId(),d.embedding().length);
                    notifySafely(d);
                    publishSafely(new UnknownEvents.Recorded(d.eventId(), d.cameraId()));
                    snapshots.trigger(d.eventId());
                }
            }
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
