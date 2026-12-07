package com.spatialcam.server.storage;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;

import jakarta.annotation.PreDestroy;

import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import com.spatialcam.server.storage.StorageDeletions.Pending;

import lombok.extern.slf4j.Slf4j;

/**
 * 삭제 대기열({@link StorageDeletions})의 오브젝트를 실제로 지운다. 대기열에 적는 쪽의 커밋 뒤({@link #kick})와 주기 sweep 에서 돈다.
 *
 * <p>한 건의 처리(한 트랜잭션): (잠금 key 가 있으면) advisory lock → 아직 대기 중인지 다시 확인 → 그 key 를 가리키는 살아 있는 행이
 * 있으면 지우지 않고 할 일만 끝냄(재전송으로 되살아난 key) → 없으면 오브젝트 삭제 → 할 일 행 삭제 → 커밋.
 * <ul>
 *   <li>오브젝트 삭제가 실패하면 그 트랜잭션은 롤백되고(할 일 행 그대로) 따로 attempts·next_attempt_at 만 올린다 —
 *       {@value #RETRY_BASE_SEC} s 부터 두 배씩, 최대 {@value #RETRY_MAX_SEC} s. 포기하지 않는다(오브젝트가 남는 것보다 계속 시도).</li>
 *   <li>S3 DeleteObject 는 없는 key 에도 성공이라 "삭제는 됐는데 할 일 행 삭제가 커밋되지 못함" 은 다음에 다시 지워도 같다(멱등).</li>
 *   <li>잠금 안에서 S3 를 부른다(한 건, 스토리지 timeout 상한) — 수신의 "put → 행 insert" 와 "행 없음 확인 → 삭제" 가 섞이지 않게
 *       하려면 필요하다. 전용 스레드 하나라 DB 커넥션은 하나만 쓴다.</li>
 *   <li>스토리지가 죽어 있으면(연속 실패) 이번 판은 멈춘다 — 대기열 전체에 timeout 을 한 번씩 치르지 않게.</li>
 * </ul>
 * 로그: 개수와 예외 클래스만(key 에는 카메라·이벤트 id 가 들어 있다 — debug 에서만).
 */
@Slf4j
@Component
public class StoragePurger {

    static final int BATCH = 100;
    static final int RETRY_BASE_SEC = 30;
    static final int RETRY_MAX_SEC = 3600;
    /** 한 판에서 이만큼 연속으로 실패하면 스토리지 장애로 보고 멈춘다. */
    static final int STOP_AFTER_FAILURES = 3;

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

    public StoragePurger(StorageDeletions deletions, ObjectStorage storage, TransactionTemplate tx) {
        this.deletions = deletions;
        this.storage = storage;
        this.tx = tx;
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

    /** 지금 시도할 것을 모두 처리한다. @return 끝낸 할 일 수(지웠거나, 되살아나 지우지 않기로 한 것) */
    public synchronized int purge() {
        int finished = 0;
        int failuresInARow = 0;
        List<Pending> batch;
        do {
            batch = deletions.due(BATCH);
            int progressed = 0;
            for (Pending p : batch) {
                if (p.kind() == null) {
                    continue;   // 모르는 종류 — 건드리지 않는다
                }
                try {
                    Boolean done = tx.execute(status -> purgeOne(p));
                    if (Boolean.TRUE.equals(done)) {
                        finished++;
                    }
                    progressed++;
                    failuresInARow = 0;
                } catch (RuntimeException e) {
                    log.debug("storage purge: {} failed", p.objectKey(), e);
                    deletions.retryAfter(p.id(), backoff(p.attempts()));
                    if (++failuresInARow >= STOP_AFTER_FAILURES) {
                        if (storageDown.compareAndSet(false, true)) {
                            log.warn("storage purge deferred — object storage unavailable: {}", e.getClass().getSimpleName());
                        }
                        return finished;
                    }
                }
            }
            if (progressed == 0) {
                break;   // 실패·모르는 종류만 남음 — 바쁜 루프 없이 다음 판에
            }
        } while (batch.size() == BATCH);
        if (storageDown.compareAndSet(true, false)) {
            log.info("storage purge resumed — object storage reachable again");
        }
        if (finished > 0) {
            log.info("storage purge: finished {} deletion(s)", finished);
        }
        return finished;
    }

    private boolean purgeOne(Pending p) {
        if (p.lockKey() != null) {
            deletions.lock(p.lockKey());
        }
        if (!deletions.stillPending(p.id())) {
            return false;   // 접두어 삭제가 같이 끝냈다
        }
        if (!deletions.referenced(p)) {
            if (p.prefix()) {
                storage.deletePrefix(p.objectKey());
                deletions.doneUnder(p.objectKey());   // 그 아래 key 는 방금 같이 지워졌다
            } else {
                storage.delete(p.objectKey());
            }
        }
        // 되살아난 접두어(그 run 에 조각이 다시 생김)는 접두어 할 일만 끝낸다 — 그 아래 key 별 할 일은 남아 각자 확인된다
        deletions.done(p.id());
        return true;
    }

    static Duration backoff(int attempts) {
        long sec = (long) RETRY_BASE_SEC << Math.min(Math.max(attempts, 0), 20);
        return Duration.ofSeconds(Math.min(sec, RETRY_MAX_SEC));
    }
}
