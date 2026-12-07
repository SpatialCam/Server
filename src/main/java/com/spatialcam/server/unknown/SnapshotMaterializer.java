package com.spatialcam.server.unknown;

import org.springframework.context.ApplicationEventPublisher;
import com.google.protobuf.ByteString;
import com.google.protobuf.InvalidProtocolBufferException;
import com.spatialcam.edge.event.v1.EventDTO;
import com.spatialcam.server.storage.ObjectStorage;
import com.spatialcam.server.storage.ObjectStorageException;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;

/**
 * Unknown 스냅샷을 events.raw 에서 꺼내 오브젝트 스토리지로 옮긴다.
 *
 * <p><b>왜 수신 경로에서 바로 올리지 않나</b>: 엣지 메타 전송은 FIFO(맨 앞 이벤트가 성공해야 다음으로)다.
 * 수신 중에 업로드하면 스토리지 장애 동안 Unknown 이벤트가 UNAVAILABLE 로 큐 맨 앞에 묶여
 * 뒤의 모든 이벤트가 멈춘다. 원본 JPEG 는 이미 events.raw 에 커밋돼 있으므로, 수신은 DB 만으로 끝내고
 * 업로드는 여기서 비동기·재시도한다 — 메타 수신이 스토리지 가용성과 무관해진다.
 *
 * <p>같은 감지를 수신 직후 트리거(업로더 스레드)와 주기 sweep(스케줄러 스레드)이 동시에 처리할 수 있다. 둘은 같은 키에 같은
 * 바이트를 올리고, 먼저 끝난 쪽만 상태를 'stored' 로 바꾼다. 늦은 쪽은 상태를 다시 읽어 'stored' 면 아무것도 하지 않는다 — 이것을
 * "사람이 지워짐" 으로 읽고 사진을 지우면 상태는 'stored' 인데 오브젝트가 없게 된다(12-07 수정, 6 MiB 사진 테스트에서 드러남).
 */
@Slf4j
@Component
public class SnapshotMaterializer {

    private static final int SWEEP_BATCH = 50;

    private final UnknownStore unknowns;
    private final ObjectStorage storage;
    private final ApplicationEventPublisher events;

    // 업로드 전용 스레드 1개 — Unknown 은 드문 사건이라 직렬 처리로 충분하고, 스토리지 장애 시
    // 동시에 수십 개 요청이 타임아웃을 기다리며 스레드를 붙잡는 일이 없다. 자동 설정 executor 에 의존하지 않음.
    private final ExecutorService uploader = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "snapshot-uploader");
        t.setDaemon(true);
        return t;
    });

    public SnapshotMaterializer(UnknownStore unknowns, ObjectStorage storage, ApplicationEventPublisher events) {
        this.unknowns = unknowns;
        this.storage = storage;
        this.events = events;
    }

    /** 수신 직후 호출 - 요청 스레드를 막지 않음. 실패하면 다음 sweep이 다시 함 */
    public void trigger(String eventId){
        try{
            uploader.execute(()->materializeQuietly(eventId));
        } catch (RejectedExecutionException e){
            // 종료 중 - pending으로 남아 다음 기동의 sweep이 처리
        }
    }

    @PreDestroy
    void shutdown(){
        uploader.shutdownNow();
    }

    /** 주기 재시도: 스토리지 장애 동안 쌓인 것, 서버 재시작 전 못 끝낸 것, 백필된 것 */
    @Scheduled(initialDelayString = "${spatialcam.unknown.snapshot-retry-ms:30000}",
                fixedDelayString = "${spatialcam.unknown.snapshot-retry-ms:30000}")
    public void sweep(){
        List<String> pending = unknowns.findPendingSnapshots(SWEEP_BATCH);
        for(String eventId : pending){
            if(!materializeQuietly(eventId)){
                return; // 스토리지가 죽어 있으면 나머지도 실패 - 다음 주기에
            }
        }
    }

    /** @return false = 스토리지 일시 장애 (재시도 대상) */
    boolean materializeQuietly(String eventId){
        try{
            materialize(eventId);
            return true;
        }catch (ObjectStorageException e){
            log.warn("snapshot upload deffered (event_id={}): {}", eventId, e.getMessage());
            return false;
        }catch (RuntimeException e){
            // DB 일시 장애 등 - pending 으로 남아 다음 sweep에서 다시
            log.warn("snapshot materialize failed (event_id={}): {}", eventId, e.toString());
            return false;
        }
    }

    void materialize(String eventId){
        byte[] raw = unknowns.loadRawEvent(eventId).orElse(null);
        if(raw == null){
            log.warn("snapshot source missing (event_id={}) - no events row", eventId);
            unknowns.markSnapshotAbsent(eventId);
            return;
        }
        EventDTO event;
        ByteString jpeg;
        try{
            event = EventDTO.parseFrom(raw);
            jpeg = event.getUnknown().getSnapshotJpeg();
        }catch (InvalidProtocolBufferException e){
            log.warn("snapshot source unreadable (event_id={}): {}", eventId, e.getMessage());
            unknowns.markSnapshotAbsent(eventId);
            return;
        }
        if(jpeg.isEmpty()){
            unknowns.markSnapshotAbsent(eventId); // 엣지가 crop 인코딩에 실패한 경우 등
            return;
        }

        String key = "snapshots/" + eventId + ".jpg";
        storage.put(key, jpeg.toByteArray(), "image/jpeg");
        if (!unknowns.markSnapshotStored(eventId, key)) {
            // pending 이 아니었다. 올린 <뒤에> 읽은 상태로 정한다 — 이 읽기 뒤에 사람이 지워지는 경우는 삭제 쪽이 처리한다:
            // markDetectionErased 가 키를 채우고(coalesce) 삭제 sweep 이 그 키를 지우는데, 그때 오브젝트는 이미 올라와 있다.
            String status = unknowns.snapshotStatus(eventId).orElse(null);
            if ("stored".equals(status) || "pending".equals(status)) {
                // stored: 겹친 다른 실행이 같은 키·같은 바이트로 먼저 끝냈다 — 지우면 그 감지의 사진이 사라진다. 신호도 그쪽이 냈다.
                // pending: 지금 코드에는 pending 으로 되돌리는 경로가 없다. 생기더라도 다음 sweep 이 같은 키로 다시 끝낸다.
                log.debug("snapshot already handled by an overlapping run event_id={} status={}", eventId, status);
                return;
            }
            // deleted: 업로드하는 사이 그 사람이 지워짐 — 방금 올린 사진을 바로 지운다. 못 지우면 키를 남겨 삭제 sweep 이 지우게.
            // absent: 겹친 실행이 raw 에서 사진을 찾지 못했다 = 그 사이 raw 에서 얼굴 데이터가 빠졌다 — 남기지 않는다.
            // 행 없음: 감지가 지워졌다 — 남기지 않는다.
            // (absent·행 없음에서 삭제가 실패하면 keepSnapshotForPurge 는 아무것도 하지 않는다 — 'deleted' 행에만 키를 남긴다.
            //  그때는 오브젝트가 남으므로 warn 으로 남긴다.)
            try {
                storage.delete(key);
            } catch (ObjectStorageException e) {
                unknowns.keepSnapshotForPurge(eventId, key);
                if (!"deleted".equals(status)) {
                    log.warn("snapshot of event_id={} (status={}) could not be removed and is not tracked for purge",
                            eventId, status);
                }
            }
            log.info("snapshot discarded event_id={} (status {} while uploading)", eventId, status);
            return;
        }
        log.info("snapshot stored event_id={} ({} bytes)", eventId, jpeg.size());
        // 화면이 썸네일을 채우게 신호. 업로더 스레드라 수신 경로와 무관 — 실패는 위 catch(RuntimeException)가 로그만 남긴다
        events.publishEvent(new UnknownEvents.SnapshotStored(eventId, event.getCameraId()));
    }

}
