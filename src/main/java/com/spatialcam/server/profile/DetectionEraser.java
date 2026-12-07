package com.spatialcam.server.profile;

import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;

import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;
import org.springframework.transaction.support.TransactionTemplate;

import com.google.protobuf.InvalidProtocolBufferException;
import com.spatialcam.edge.event.v1.EventDTO;
import com.spatialcam.server.storage.ObjectStorage;
import com.spatialcam.server.storage.ObjectStorageException;

import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;

/**
 * 프로필 삭제 = 그 사람의 생체 정보(얼굴 사진·Re-ID 벡터) 실제 삭제 (사용자 결정 2026-12-01, V12).
 *
 * <p>묶인 감지(UnknownDetected)마다:
 * <ol>
 *   <li><b>프로필 삭제와 같은 트랜잭션</b>({@link #eraseLinkedTo}): events.raw 에서 {@code snapshot_jpeg}·{@code embedding} 을
 *       뺀 직렬화로 바꾸고(나머지 필드는 그대로), unknowns 는 {@code snapshot_status = 'deleted'}·embedding null. 이 둘이 같이
 *       커밋되므로 "deleted 인데 raw 에 사진이 남은" 상태가 없다. raw 를 남겨 두면 SnapshotMaterializer·UnknownBackfill 이
 *       거기서 사진을 다시 만들 수 있었다.</li>
 *   <li><b>커밋 뒤</b>({@link #purgeObjects}): 오브젝트 스토리지의 사진을 지우고 snapshot_key 를 비운다. 스토리지 장애면 키를
 *       남겨 두고 sweep 이 다시 지운다(남아 있는 키 = 아직 안 지워짐).</li>
 * </ol>
 * 피드는 status 'stored' 인 사진만 보여 주므로 커밋 즉시 화면에서 사라진다(스토리지 삭제 전이라도).
 *
 * <p>남기는 것: unknowns 행의 camera_id·local_id·detected_at·profile_id(삭제된 프로필) — 로컬 id as-of 해석의 근거라
 * 지우면 같은 로컬 id 의 나중 이벤트가 더 오래된 다른 사람 링크로 되돌아간다. 생체 정보가 아니다. 이벤트 행·클립(사건 기록)도 남긴다.
 *
 * <p>sweep({@link #sweep}, 기동 직후 1회 + 주기): (1) 삭제된 프로필에 묶였는데 아직 지우지 않은 감지 — 이 기능 이전에 삭제된
 * 프로필, 그리고 업로드와 겹쳐 materializer 가 상태를 'stored'/'absent' 로 덮어쓴 경우 — 를 감지마다 한 트랜잭션으로 같은 처리,
 * (2) 스토리지에 남은 사진 삭제. 두 단계 모두 멱등이라 몇 번 돌아도 안전하다.
 *
 * <p>로그: event_id 와 개수만(이름·사진 내용 없음).
 */
@Slf4j
@Component
public class DetectionEraser {

    static final int SWEEP_BATCH = 100;

    private final ProfileStore store;
    private final ObjectStorage storage;
    private final TransactionTemplate tx;
    /** 커밋 뒤 스토리지 삭제 — 요청 스레드가 스토리지를 기다리지 않게. 한 스레드라 purge 가 겹치지 않는다. */
    private final ExecutorService purger = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "snapshot-purger");
        t.setDaemon(true);
        return t;
    });
    /** 스토리지 장애 로그는 연속 실패의 첫 번째만 WARN. */
    private final AtomicBoolean storageDown = new AtomicBoolean();

    public DetectionEraser(ProfileStore store, ObjectStorage storage, TransactionTemplate tx) {
        this.store = store;
        this.storage = storage;
        this.tx = tx;
    }

    @PreDestroy
    void shutdown() {
        purger.shutdownNow();
    }

    /** 호출자(프로필 삭제)의 트랜잭션 안에서. 묶인 감지 전부의 raw 정리 + 상태 'deleted'. */
    void eraseLinkedTo(String profileId) {
        List<String> detections = store.linkedDetections(profileId);
        detections.forEach(this::eraseDetection);
        if (!detections.isEmpty()) {
            log.info("profile {}: erased face data of {} detection(s)", profileId, detections.size());
        }
    }

    private void eraseDetection(String eventId) {
        store.rawEvent(eventId).ifPresent(raw -> {
            byte[] scrubbed = scrub(eventId, raw);
            if (scrubbed != raw) {
                store.replaceRaw(eventId, scrubbed);
            }
        });
        store.markDetectionErased(eventId);
    }

    /**
     * raw(EventDTO)에서 UnknownData 의 얼굴 사진·Re-ID 벡터만 뺀다. 나머지 필드(모르는 필드 포함)는 protobuf 가 그대로 보존.
     * <b>proto 에 생체 정보 필드가 새로 생기면(예: 얼굴 crop 추가) 여기서도 지워야 한다</b> — 지금은 UnknownData.snapshot_jpeg·embedding·
     * scene_jpeg(SceneObject 는 id 문자열만). scene_jpeg 는 수신 때 raw 에 넣지 않지만(UnknownIngest) 그 전에 저장된 raw 가 있을 수 있어 같이 뺀다.
     * 지울 것이 없으면 같은 배열을 돌려준다. 해석할 수 없는 raw 는 생체 정보가 들어 있을 수 있으므로 빈 바이트로 바꾼다
     * (그 이벤트의 정형 컬럼 — 종류·시각·카메라 — 은 events 행에 남는다).
     */
    public static byte[] scrub(String eventId, byte[] raw) {
        EventDTO event;
        try {
            event = EventDTO.parseFrom(raw);
        } catch (InvalidProtocolBufferException e) {
            log.warn("detection {}: raw event unreadable — replaced with empty bytes to drop any face data", eventId);
            return new byte[0];
        }
        if (!event.hasUnknown()
                || (event.getUnknown().getSnapshotJpeg().isEmpty() && event.getUnknown().getEmbeddingCount() == 0
                    && event.getUnknown().getSceneJpeg().isEmpty())) {
            return raw;
        }
        EventDTO.Builder b = event.toBuilder();
        b.getUnknownBuilder().clearSnapshotJpeg().clearEmbedding().clearSceneJpeg();
        return b.build().toByteArray();
    }

    /** 프로필 삭제가 커밋되면 그 사진들을 스토리지에서 지운다(비동기). 롤백되면 이 신호도 없다. */
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void on(ProfileChanged e) {
        if (e.kind() == ProfileChanged.Kind.DELETED) {
            try {
                purger.execute(this::purgeQuietly);
            } catch (RejectedExecutionException ex) {
                // 종료 중 — 다음 기동의 sweep 이 지운다(키가 남아 있으므로)
                log.debug("snapshot purge not scheduled (shutting down)");
            }
        }
    }

    /** 감지 이벤트를 지웠으면 그 사진도 바로 지운다({@link DetectionRemoval} 이 'deleted' 로 적어 둔 것). 감지가 없었으면 할 일 없음. */
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void on(com.spatialcam.server.event.EventsDeleted e) {
        try {
            purger.execute(this::purgeQuietly);
        } catch (RejectedExecutionException ex) {
            log.debug("snapshot purge not scheduled (shutting down)");
        }
    }

    /**
     * 기동 직후 1회(이미 삭제된 프로필의 데이터) + 주기 재시도. 1단계는 감지마다 따로 — 한 감지가 계속 실패해도 나머지는 진행하고
     * (그 감지는 다음 주기에 다시), 2단계(스토리지 삭제)는 1단계 성패와 무관하게 돈다.
     */
    @Scheduled(initialDelayString = "${spatialcam.profile.erase-initial-delay-ms:10000}",
               fixedDelayString = "${spatialcam.profile.erase-sweep-ms:30000}")
    public void sweep() {
        eraseDetectionsOfDeletedProfiles();
        purgeQuietly();
    }

    private void eraseDetectionsOfDeletedProfiles() {
        int erased = 0;
        int failed = 0;
        try {
            List<String> pending;
            int progressed;
            do {
                pending = store.detectionsToErase(SWEEP_BATCH);
                progressed = 0;
                for (String eventId : pending) {
                    try {
                        tx.executeWithoutResult(s -> eraseDetection(eventId));   // 감지마다 한 트랜잭션
                        erased++;
                        progressed++;
                    } catch (RuntimeException e) {
                        failed++;   // 이 감지만 건너뛴다 — 다음 주기에 다시
                        log.warn("detection {}: erase failed: {}", eventId, e.getClass().getSimpleName());
                    }
                }
                // 꽉 찬 배치에서 하나라도 진행했을 때만 다음 배치 — 같은 실패 감지들만 남으면 이번 주기는 끝(바쁜 루프 없음)
            } while (pending.size() == SWEEP_BATCH && progressed > 0);
        } catch (RuntimeException e) {
            // 조회 자체 실패(DB 일시 장애 등) — 다음 주기에 다시
            log.warn("detection erase sweep failed: {}", e.getClass().getSimpleName());
        }
        if (erased > 0 || failed > 0) {
            log.info("erased face data of {} detection(s) linked to deleted profiles ({} failed, retried next sweep)",
                    erased, failed);
        }
    }

    private void purgeQuietly() {
        try {
            purgeObjects();
        } catch (RuntimeException e) {
            log.warn("snapshot purge failed: {}", e.getClass().getSimpleName());
        }
    }

    /** 스토리지에 남은 사진을 지운다. 스토리지가 죽어 있으면 멈추고 다음 sweep 에 맡긴다. */
    synchronized void purgeObjects() {
        List<ProfileStore.ErasedSnapshot> batch;
        int purged = 0;
        do {
            batch = store.snapshotsToPurge(SWEEP_BATCH);
            for (ProfileStore.ErasedSnapshot s : batch) {
                try {
                    storage.delete(s.objectKey());
                } catch (ObjectStorageException e) {
                    if (storageDown.compareAndSet(false, true)) {
                        log.warn("snapshot purge deferred — object storage unavailable: {}", e.getMessage());
                    }
                    return;
                }
                store.clearPurgedSnapshot(s.eventId(), s.objectKey());
                purged++;
            }
        } while (batch.size() == SWEEP_BATCH);
        if (storageDown.compareAndSet(true, false)) {
            log.info("snapshot purge resumed — object storage reachable again");
        }
        if (purged > 0) {
            log.info("purged {} erased snapshot object(s)", purged);
        }
    }
}
