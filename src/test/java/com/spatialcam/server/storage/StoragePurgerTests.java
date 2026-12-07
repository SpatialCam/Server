package com.spatialcam.server.storage;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

import com.spatialcam.server.S3TestcontainersConfiguration;
import com.spatialcam.server.TestcontainersConfiguration;
import com.spatialcam.server.metrics.AppMetrics;
import com.spatialcam.server.storage.StorageDeletions.Kind;

/**
 * 삭제 대기열(V22)과 purger: 실패는 남겨 두고 늦춰 다시, 되살아난 key 는 지우지 않음, 접두어는 그 run 의 할 일까지 끝냄, 수신과 같은
 * 잠금으로 직렬화. 실제 Postgres, 스토리지는 호출을 기록하는 가짜(실패를 만들 수 있게). 컨텍스트의 주기 sweep 은 이 시험의 행을
 * 건드리지 않게 멀리 미룬다.
 */
@SpringBootTest(properties = {
        "spring.grpc.server.port=0",
        "spatialcam.auth.admin-password=purger-test-admin",
        "spatialcam.auth.jwt-secret=dGVzdC1qd3Qtc2VjcmV0LTAxMjM0NTY3ODlhYmNkZWY=",
        "spatialcam.storage.purge-initial-delay-ms=3600000"
})
@Import({TestcontainersConfiguration.class, S3TestcontainersConfiguration.class})
class StoragePurgerTests {

    static final String RUN = "run-1";

    @Autowired
    JdbcClient jdbc;

    @Autowired
    StorageDeletions deletions;

    @Autowired
    TransactionTemplate tx;

    private RecordingStorage storage;
    private StoragePurger purger;
    private String camera;
    private String prefix;
    private String lock;

    @BeforeEach
    void setUp() {
        storage = new RecordingStorage();
        purger = new StoragePurger(deletions, storage, tx, AppMetrics.NOOP);
        camera = "cam-purge-" + UUID.randomUUID();
        prefix = "segments/" + camera + "/" + RUN + "/";
        lock = "segment-run:" + camera + "/" + RUN;
        // 다른 시험(클래스)이 남긴 할 일이 이 purger(가짜 스토리지)로 처리되지 않게 멀리 미룬다
        jdbc.sql("update storage_deletions set next_attempt_at = now() + interval '1 day'").update();
    }

    @Test
    void failedDeletionStaysQueuedAndIsRetriedLater() {
        String key = prefix + "0.ts";
        deletions.enqueueSegment(camera, RUN, key, lock);
        storage.failing = true;

        assertThat(purger.purge()).isZero();
        assertThat(attempts(key)).isEqualTo(1);

        storage.failing = false;
        assertThat(purger.purge()).isZero();           // 아직 다시 시도할 때가 아니다(backoff)
        assertThat(attempts(key)).isEqualTo(1);
        assertThat(storage.deleted).isEmpty();

        makeDue(key);
        assertThat(purger.purge()).isEqualTo(1);
        assertThat(storage.deleted).containsExactly(key);
        assertThat(pending(key)).isFalse();
    }

    @Test
    void keyWhoseRowCameBackIsNotDeleted() {
        String key = prefix + "0.ts";
        segmentRow(key);
        deletions.enqueueRun(camera, RUN, prefix, lock);   // 그 run 에 조각이 다시 생겼다 — 접두어도 지우면 안 된다
        deletions.enqueueSegment(camera, RUN, key, lock);

        assertThat(purger.purge()).isEqualTo(2);

        assertThat(storage.deleted).isEmpty();
        assertThat(storage.deletedPrefixes).isEmpty();
        assertThat(pending(key)).isFalse();
        assertThat(pending(prefix)).isFalse();
    }

    @Test
    void prefixDeletionAlsoFinishesTheKeysOfThatRun() {
        deletions.enqueueRun(camera, RUN, prefix, lock);   // SegmentGc 와 같은 순서: 접두어 먼저
        deletions.enqueueSegment(camera, RUN, prefix + "0.ts", lock);
        deletions.enqueueSegment(camera, RUN, prefix + "1.ts", lock);

        purger.purge();

        assertThat(storage.deletedPrefixes).containsExactly(prefix);
        assertThat(storage.deleted).isEmpty();   // 접두어가 먼저 처리돼 key 별 호출이 필요 없다
        assertThat(pendingUnder(prefix)).isZero();
    }

    @Test
    void enqueueIsIdempotentAndMakesTheKeyDueAgain() {
        String key = prefix + "0.ts";
        deletions.enqueueSegment(camera, RUN, key, lock);
        storage.failing = true;
        purger.purge();                                   // 실패 → 뒤로 밀림
        storage.failing = false;

        deletions.enqueueSegment(camera, RUN, key, lock);   // 같은 key 를 다시 적으면 바로 시도 대상, 실패 횟수도 처음부터
        assertThat(attempts(key)).isZero();
        assertThat(purger.purge()).isEqualTo(1);
        assertThat(storage.deleted).containsExactly(key);
    }

    /** 검토 12-07 S1 방어: 잠금 key 없는 삭제는 적을 수 없다(잠금 없이는 "행 없음 확인 → 삭제" 가 수신과 섞인다). */
    @Test
    void deletionWithoutALockKeyIsRejected() {
        assertThatThrownBy(() -> deletions.enqueue(Kind.CLIP, "clips/x.mp4", null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> deletions.enqueue(Kind.KEYFRAME, "keyframes/x.jpg", " "))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> deletions.enqueueSegment(camera, RUN, prefix + "0.ts", null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> deletions.enqueue(Kind.SEGMENT, prefix + "0.ts", lock))
                .isInstanceOf(IllegalArgumentException.class);   // 조각은 run 과 함께
    }

    /**
     * 수신과 같은 잠금: 수신이 run 잠금을 잡고 "put → 행 insert" 를 하는 동안 purger 는 기다리고, 수신이 커밋한 뒤에는 살아난 행을
     * 보고 지우지 않는다. 잠금을 잡지 않거나 다른 key 로 잡으면 purger 가 먼저 끝나 오브젝트를 지운다(이 시험이 실패한다).
     */
    @Test
    void purgerWaitsForTheIngestHoldingTheRunLock() throws Exception {
        String key = prefix + "0.ts";
        deletions.enqueueSegment(camera, RUN, key, lock);
        CountDownLatch locked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);

        CompletableFuture<Void> ingest = CompletableFuture.runAsync(() -> tx.executeWithoutResult(status -> {
            jdbc.sql("select pg_advisory_xact_lock(hashtextextended(?, 0))").param(lock).query((rs, n) -> 1).list();
            locked.countDown();
            await(release);
            segmentRow(key);   // 재전송: (오브젝트 put 뒤) 행 insert — 커밋과 함께 잠금이 풀린다
        }));
        assertThat(locked.await(10, TimeUnit.SECONDS)).isTrue();
        CompletableFuture<Integer> purge = CompletableFuture.supplyAsync(purger::purge);

        // purger 가 그 잠금을 실제로 기다리는 것을 DB 에서 확인한다(시간에 기대지 않는다): 부여되지 않은 advisory lock 요청이 생긴다
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (jdbc.sql("select count(*) from pg_locks where locktype = 'advisory' and not granted")
                .query(Integer.class).single() == 0) {
            assertThat(purge).as("purger finished without waiting for the run lock").isNotDone();
            assertThat(System.nanoTime()).isLessThan(deadline);
            Thread.sleep(20);
        }
        assertThat(purge).isNotDone();          // 잠금을 기다리는 중
        assertThat(storage.deleted).isEmpty();
        release.countDown();
        ingest.get(10, TimeUnit.SECONDS);

        assertThat(purge.get(10, TimeUnit.SECONDS)).isEqualTo(1);
        assertThat(storage.deleted).isEmpty();  // 살아난 행을 보고 지우지 않았다
        assertThat(pending(key)).isFalse();
    }

    /** 스토리지 장애: 연속 3건 실패하면 그 판을 멈춘다(대기열 전체에 timeout 을 치르지 않는다). 나머지는 건드리지 않는다. */
    @Test
    void stopsTheRunAfterThreeStorageFailuresInARow() {
        for (int i = 0; i < 5; i++) {
            deletions.enqueueSegment(camera, RUN, prefix + i + ".ts", lock);
        }
        storage.failing = true;

        assertThat(purger.purge()).isZero();

        assertThat(jdbc.sql("select count(*) from storage_deletions where starts_with(object_key, ?) and attempts = 1")
                .param(prefix).query(Integer.class).single()).isEqualTo(StoragePurger.STOP_AFTER_FAILURES);
        assertThat(jdbc.sql("select count(*) from storage_deletions where starts_with(object_key, ?) and attempts = 0")
                .param(prefix).query(Integer.class).single()).isEqualTo(2);
    }

    /**
     * 검토 12-07 S5: 모르는 종류·아직 지원하지 않는 SNAPSHOT 은 지우지 않고 뒤로만 미룬다 — 스토리지 장애로 세지 않고(판이 멈추지
     * 않음), 대기열 앞에 남아 뒤의 정상 항목을 막지도 않는다.
     */
    @Test
    void unsupportedKindsArePostponedWithoutBlockingTheRest() {
        for (int i = 0; i < 4; i++) {
            raw("future/" + camera + "/" + i, "hologram");
        }
        deletions.enqueue(Kind.SNAPSHOT, "snapshots/" + camera + ".jpg", "snapshot:" + camera);
        String key = prefix + "0.ts";
        deletions.enqueueSegment(camera, RUN, key, lock);

        assertThat(purger.purge()).isEqualTo(1);

        assertThat(storage.deleted).containsExactly(key);
        assertThat(jdbc.sql("""
                        select count(*) from storage_deletions
                        where (starts_with(object_key, ?) or object_key = ?) and attempts = 0 and next_attempt_at > now() + interval '30 minutes'
                        """).params("future/" + camera + "/", "snapshots/" + camera + ".jpg").query(Integer.class).single())
                .isEqualTo(5);
        assertThat(purger.purge()).isZero();   // 다시 돌려도 같은 행을 붙들고 있지 않다
    }

    /** 스토리지가 아닌 실패(여기서는 삭제 도중의 런타임 오류)는 그 항목만 미루고 다음 항목을 계속 처리한다. */
    @Test
    void nonStorageFailureDoesNotStopTheRun() {
        String bad = prefix + "0.ts";
        String good = prefix + "1.ts";
        deletions.enqueueSegment(camera, RUN, bad, lock);
        deletions.enqueueSegment(camera, RUN, good, lock);
        storage.brokenKey = bad;

        assertThat(purger.purge()).isEqualTo(1);

        assertThat(storage.deleted).contains(good);
        assertThat(attempts(bad)).isEqualTo(1);
        assertThat(pending(good)).isFalse();
    }

    /**
     * 오브젝트는 지워졌는데 할 일 행 삭제가 커밋되지 못한 경우(삭제 호출이 끝난 뒤 트랜잭션이 깨짐): 행이 남아 다시 지운다 — 없는 key 를
     * 지워도 성공이라 결과는 같다.
     */
    @Test
    void deletionIsRepeatedWhenTheQueueRowCouldNotBeRemoved() {
        String key = prefix + "0.ts";
        deletions.enqueueSegment(camera, RUN, key, lock);
        storage.failAfterDeleting = true;

        assertThat(purger.purge()).isZero();
        assertThat(storage.deleted).containsExactly(key);   // 스토리지에서는 이미 지워졌다
        assertThat(pending(key)).isTrue();                  // 할 일은 남았다

        storage.failAfterDeleting = false;
        makeDue(key);
        assertThat(purger.purge()).isEqualTo(1);
        assertThat(storage.deleted).containsExactly(key, key);
        assertThat(pending(key)).isFalse();
    }

    /** 인스턴스 둘이 같은 대기열을 같이 비워도 key 마다 한 번만 지운다(잠금 뒤 "아직 대기 중인가" 를 다시 본다). */
    @Test
    void twoPurgersDoNotDeleteTheSameKeyTwice() throws Exception {
        int n = 20;
        for (int i = 0; i < n; i++) {
            deletions.enqueueSegment(camera, RUN, prefix + i + ".ts", lock);
        }
        StoragePurger other = new StoragePurger(deletions, storage, tx, AppMetrics.NOOP);

        CompletableFuture<Integer> a = CompletableFuture.supplyAsync(purger::purge);
        CompletableFuture<Integer> b = CompletableFuture.supplyAsync(other::purge);

        assertThat(a.get(30, TimeUnit.SECONDS) + b.get(30, TimeUnit.SECONDS)).isEqualTo(n);
        assertThat(storage.deleted).hasSize(n).doesNotHaveDuplicates();
        assertThat(pendingUnder(prefix)).isZero();
    }

    /** 클립·대표 프레임: clips 행이 그 key 를 가리키면 지우지 않고, 아니면 지운다. */
    @Test
    void clipAndKeyframeKeysAreCheckedAgainstTheClipRow() {
        String event = "ev-" + UUID.randomUUID();
        String liveClip = "clips/" + camera + "/" + event + ".mp4";
        String liveFrame = "keyframes/" + camera + "/" + event + ".jpg";
        jdbc.sql("""
                        insert into clips (event_id, camera_id, object_key, content_type, size_bytes, keyframe_key)
                        values (?, ?, ?, 'video/mp4', 10, ?)
                        """).params(event, camera, liveClip, liveFrame).update();
        String goneClip = "clips/" + camera + "/gone.mp4";
        String goneFrame = "keyframes/" + camera + "/gone.jpg";
        String clipLock = "clip:" + camera + "/" + event;
        deletions.enqueue(Kind.CLIP, liveClip, clipLock);
        deletions.enqueue(Kind.KEYFRAME, liveFrame, clipLock);
        deletions.enqueue(Kind.CLIP, goneClip, clipLock);
        deletions.enqueue(Kind.KEYFRAME, goneFrame, clipLock);

        assertThat(purger.purge()).isEqualTo(4);

        assertThat(storage.deleted).containsExactlyInAnyOrder(goneClip, goneFrame);
    }

    @Test
    void purgeRefusesToRunInsideATransaction() {
        assertThatThrownBy(() -> tx.executeWithoutResult(status -> purger.purge())).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void backoffDoublesUpToTheCap() {
        assertThat(StoragePurger.backoff(0)).isEqualTo(Duration.ofSeconds(30));
        assertThat(StoragePurger.backoff(1)).isEqualTo(Duration.ofSeconds(60));
        assertThat(StoragePurger.backoff(3)).isEqualTo(Duration.ofSeconds(240));
        assertThat(StoragePurger.backoff(50)).isEqualTo(Duration.ofSeconds(StoragePurger.RETRY_MAX_SEC));
    }

    @Test
    void backlogCountsTheQueueAndItsOldestEntry() {
        deletions.enqueueSegment(camera, RUN, prefix + "0.ts", lock);
        jdbc.sql("update storage_deletions set enqueued_at = now() - interval '2 hours' where object_key = ?")
                .param(prefix + "0.ts").update();

        StorageDeletions.Backlog b = deletions.backlog();

        assertThat(b.pending()).isPositive();
        assertThat(b.oldestAgeSec()).isGreaterThanOrEqualTo(7200);
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(20, TimeUnit.SECONDS)) {
                throw new IllegalStateException("latch not released");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    private void segmentRow(String key) {
        jdbc.sql("""
                        insert into recording_segments (camera_id, run_id, segment_index, start_wall_ms, end_wall_ms,
                                                        segment_end, content_type, total_bytes, object_key)
                        values (?, ?, 0, 1000, 2000, 1, 'video/mp2t', 10, ?)
                        """).params(camera, RUN, key).update();
    }

    /** 코드가 적지 못하는 행(모르는 종류)을 직접 넣는다. */
    private void raw(String key, String kind) {
        jdbc.sql("insert into storage_deletions (object_key, kind, lock_key) values (?, ?, ?)").params(key, kind, "x:" + key)
                .update();
    }

    private void makeDue(String key) {
        jdbc.sql("update storage_deletions set next_attempt_at = now() where object_key = ?").param(key).update();
    }

    private int attempts(String key) {
        return jdbc.sql("select attempts from storage_deletions where object_key = ?").param(key).query(Integer.class).single();
    }

    private boolean pending(String key) {
        return jdbc.sql("select exists (select 1 from storage_deletions where object_key = ?)").param(key)
                .query(Boolean.class).single();
    }

    private int pendingUnder(String keyPrefix) {
        return jdbc.sql("select count(*) from storage_deletions where starts_with(object_key, ?)").param(keyPrefix)
                .query(Integer.class).single();
    }

    /** 삭제 호출만 기록한다. failing 이면 스토리지 장애처럼, brokenKey 는 그 key 만 스토리지가 아닌 오류로 실패한다. */
    static class RecordingStorage implements ObjectStorage {
        final List<String> deleted = new CopyOnWriteArrayList<>();
        final List<String> deletedPrefixes = new CopyOnWriteArrayList<>();
        volatile boolean failing;
        volatile boolean failAfterDeleting;
        volatile String brokenKey;

        @Override
        public void put(String key, Path file, String contentType) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void put(String key, byte[] bytes, String contentType) {
            throw new UnsupportedOperationException();
        }

        @Override
        public String downloadUrl(String key) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Optional<byte[]> read(String key) {
            return Optional.empty();
        }

        @Override
        public void delete(String key) {
            if (failing) {
                throw new ObjectStorageException("delete failed: test", null);
            }
            if (key.equals(brokenKey)) {
                throw new IllegalStateException("not a storage failure");
            }
            deleted.add(key);
            if (failAfterDeleting) {
                throw new IllegalStateException("transaction broke after the object was deleted");
            }
        }

        @Override
        public void deletePrefix(String prefix) {
            if (failing) {
                throw new ObjectStorageException("prefix delete failed: test", null);
            }
            deletedPrefixes.add(prefix);
        }
    }
}
