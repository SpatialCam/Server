package com.spatialcam.server.storage;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import jakarta.annotation.PreDestroy;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.spatialcam.server.metrics.AppMetrics;
import com.spatialcam.server.storage.StorageDeletions.Pending;

import lombok.extern.slf4j.Slf4j;

/**
 * 삭제 대기열({@link StorageDeletions})의 오브젝트를 실제로 지운다. 대기열에 적는 쪽의 커밋 뒤({@link #kick})와 주기 sweep 에서 돈다.
 *
 * <p>한 건의 처리(한 트랜잭션): advisory lock → 아직 대기 중인지 다시 확인 → 그 key 를 가리키는 살아 있는 행이 있으면 지우지 않고
 * 할 일만 끝냄(재전송으로 되살아난 key) → 없으면 오브젝트 삭제 → 할 일 행 삭제 → 커밋.
 * <ul>
 *   <li><b>스토리지 실패</b>({@link ObjectStorageException}): 그 트랜잭션은 롤백되고(할 일 행 그대로) attempts·next_attempt_at 만
 *       올린다 — {@value #RETRY_BASE_SEC} s 부터 두 배씩, 최대 {@value #RETRY_MAX_SEC} s. 포기하지 않는다(오브젝트가 남는 것보다 계속
 *       시도). 연속 {@value #STOP_AFTER_FAILURES}건이면 스토리지 장애로 보고 이번 판을 멈춘다(대기열 전체에 timeout 을 치르지 않게).</li>
 *   <li><b>그 밖의 실패</b>(DB 오류·잠금 대기 timeout 등): 같은 backoff 로 미루지만 스토리지 장애로 세지 않는다(판을 멈추지 않고,
 *       "object storage unavailable" 로 기록하지 않는다).</li>
 *   <li><b>처리할 수 없는 행</b>(모르는 종류, 아직 확인 규칙이 없는 SNAPSHOT): 지우지 않고 {@value #RETRY_MAX_SEC} s 뒤로만 미룬다 —
 *       대기열 앞에 남아 뒤의 정상 항목을 막지 않게.</li>
 *   <li>S3 DeleteObject 는 없는 key 에도 성공이라 "삭제는 됐는데 할 일 행 삭제가 커밋되지 못함" 은 다음에 다시 지워도 같다(멱등).</li>
 *   <li>잠금 안에서 S3 를 부른다 — 수신의 "put → 행 insert" 와 "행 없음 확인 → 삭제" 가 섞이지 않게 하려면 필요하다. key 하나는
 *       호출 1번(스토리지 timeout 상한), run 접두어는 목록 1번 + 1000개마다 묶음 삭제 1번이라 run 길이에 따라 늘어난다
 *       (조각 10 s 기준 1000개 ≈ 2.8 h 분량). 전용 스레드 하나라 DB 커넥션은 하나만 쓴다.</li>
 *   <li>남는 위험(이 설계로는 닫지 못한다): "행 없음" 확인 뒤 S3 호출 중에 이 Postgres 세션이 죽으면 advisory lock 이 풀려, 그 틈에
 *       재전송의 put + insert 가 끝난 뒤 삭제가 도착할 수 있다. 세션 단절과 같은 key 재전송이 수 초 안에 겹쳐야 한다.</li>
 * </ul>
 * 지표: {@code spatialcam.storage.deletions.pending}(대기 건수), {@code spatialcam.storage.deletions.oldest.age}(가장 오래된 것의 나이, 초)
 * — 매 판 끝에 갱신. 계속 실패하는 항목은 포기하지 않으므로 이 둘이 줄지 않는 것으로 드러난다.
 * 로그: 개수와 예외 클래스만(key 에는 카메라·이벤트 id 가 들어 있다 — debug 에서만).
 */
@Slf4j
@Component
public class StoragePurger {

    static final int BATCH = 100;
    static final int RETRY_BASE_SEC = 30;
    static final int RETRY_MAX_SEC = 3600;
    /** 한 판에서 스토리지 실패가 이만큼 연속되면 장애로 보고 멈춘다. */
    static final int STOP_AFTER_FAILURES = 3;

    private enum Outcome { FINISHED, ALREADY_DONE, UNSUPPORTED }

    private final StorageDeletions deletions;
    private final ObjectStorage storage;
    private final TransactionTemplate tx;

    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "storage-purger");
        t.setDaemon(true);
        return t;
    });
    /** 대기 중인 kick 이 이미 있으면 또 넣지 않는다. */
    private final AtomicBoolean queued = new AtomicBoolean();
    private final AtomicBoolean storageDown = new AtomicBoolean();
    private final AtomicLong pendingGauge = new AtomicLong();
    private final AtomicLong oldestAgeGauge = new AtomicLong();

    @Autowired
    public StoragePurger(StorageDeletions deletions, ObjectStorage storage, TransactionTemplate tx, AppMetrics metrics) {
        this.deletions = deletions;
        this.storage = storage;
        this.tx = tx;
        metrics.gauge("spatialcam.storage.deletions.pending",
                "Object storage deletions waiting in the queue (as of the last purge run)", pendingGauge::get);
        metrics.gauge("spatialcam.storage.deletions.oldest.age",
                "Age in seconds of the oldest queued object storage deletion (as of the last purge run)", oldestAgeGauge::get);
    }

    @PreDestroy
    void stop() {
        worker.shutdownNow();
    }

    /** 대기열에 적은 트랜잭션이 커밋된 뒤 부른다(비동기 — 부른 쪽은 스토리지를 기다리지 않는다). */
    public void kick() {
        if (!queued.compareAndSet(false, true)) {
            return;
        }
        try {
            worker.execute(() -> {
                queued.set(false);
                purgeQuietly();
            });
        } catch (RejectedExecutionException e) {
            queued.set(false);   // 종료 중 — 다음 기동의 sweep 이 지운다(대기열은 DB 에 있다)
        }
    }

    /** 기동 직후(지난 실행이 남긴 것) + 주기 재시도. */
    @Scheduled(initialDelayString = "${spatialcam.storage.purge-initial-delay-ms:15000}",
            fixedDelayString = "${spatialcam.storage.purge-interval-ms:60000}")
    public void sweep() {
        kick();
    }

    private void purgeQuietly() {
        try {
            purge();
        } catch (RuntimeException e) {
            log.warn("storage purge failed: {}", e.getClass().getSimpleName());
        }
    }

    /**
     * 지금 시도할 것을 모두 처리한다. 항목마다 자기 트랜잭션이어야 하므로 <b>호출자의 트랜잭션 안에서는 부를 수 없다</b>.
     *
     * @return 끝낸 할 일 수(지웠거나, 되살아나 지우지 않기로 한 것)
     */
    public synchronized int purge() {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("purge() must not run inside a transaction");
        }
        int finished = 0;
        try {
            finished = purgeDue();
        } finally {
            refreshBacklog();
        }
        if (finished > 0) {
            log.info("storage purge: finished {} deletion(s)", finished);
        }
        return finished;
    }

    private int purgeDue() {
        int finished = 0;
        int storageFailuresInARow = 0;
        List<Pending> batch;
        do {
            batch = deletions.due(BATCH);
            for (Pending p : batch) {
                try {
                    Outcome outcome = p.kind() == null ? Outcome.UNSUPPORTED : tx.execute(status -> purgeOne(p));
                    if (outcome == Outcome.UNSUPPORTED) {
                        deletions.postpone(p.id(), Duration.ofSeconds(RETRY_MAX_SEC));
                        log.debug("storage purge: {} is of a kind this version does not delete — postponed", p.objectKey());
                    } else if (outcome == Outcome.FINISHED) {
                        finished++;
                    }
                    storageFailuresInARow = 0;
                } catch (ObjectStorageException e) {
                    log.debug("storage purge: {} failed", p.objectKey(), e);
                    deletions.retryAfter(p.id(), backoff(p.attempts()));
                    if (++storageFailuresInARow >= STOP_AFTER_FAILURES) {
                        if (storageDown.compareAndSet(false, true)) {
                            log.warn("storage purge deferred — object storage unavailable: {}", e.getMessage());
                        }
                        return finished;
                    }
                } catch (RuntimeException e) {
                    // 스토리지 장애가 아니다(DB 오류, 잠금 대기 timeout 등) — 이 항목만 미루고 계속
                    storageFailuresInARow = 0;
                    log.warn("storage purge: one deletion failed and will be retried: {}", e.getClass().getSimpleName());
                    log.debug("storage purge: {} failed", p.objectKey(), e);
                    deletions.retryAfter(p.id(), backoff(p.attempts()));
                }
            }
            // 처리한 행은 모두 대기열에서 빠지거나 뒤로 밀렸다 → 꽉 찬 배치였으면 다음 배치(같은 행이 다시 나오지 않는다)
        } while (batch.size() == BATCH);
        if (storageDown.compareAndSet(true, false)) {
            log.info("storage purge resumed — object storage reachable again");
        }
        return finished;
    }

    private Outcome purgeOne(Pending p) {
        deletions.lock(p.lockKey());
        if (!deletions.stillPending(p.id())) {
            return Outcome.ALREADY_DONE;   // run 접두어 삭제나 다른 인스턴스가 끝냈다
        }
        boolean referenced;
        try {
            referenced = deletions.referenced(p);
        } catch (UnsupportedOperationException e) {
            return Outcome.UNSUPPORTED;
        }
        if (!referenced) {
            if (p.prefix()) {
                storage.deletePrefix(p.objectKey());
                deletions.doneForRun(p.cameraId(), p.runId());   // 그 run 의 key 들은 방금 같이 지워졌다
            } else {
                storage.delete(p.objectKey());
            }
        }
        // 되살아난 run(조각이 다시 생김)은 접두어 할 일만 끝낸다 — key 별 할 일은 남아 각자 확인된다
        deletions.done(p.id());
        return Outcome.FINISHED;
    }

    private void refreshBacklog() {
        try {
            StorageDeletions.Backlog b = deletions.backlog();
            pendingGauge.set(b.pending());
            oldestAgeGauge.set(b.oldestAgeSec());
        } catch (RuntimeException e) {
            log.debug("storage purge: backlog not refreshed", e);
        }
    }

    static Duration backoff(int attempts) {
        long sec = (long) RETRY_BASE_SEC << Math.min(Math.max(attempts, 0), 20);
        return Duration.ofSeconds(Math.min(sec, RETRY_MAX_SEC));
    }
}
