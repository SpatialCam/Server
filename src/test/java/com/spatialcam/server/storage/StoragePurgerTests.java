package com.spatialcam.server.storage;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

import com.spatialcam.server.S3TestcontainersConfiguration;
import com.spatialcam.server.TestcontainersConfiguration;
import com.spatialcam.server.storage.StorageDeletions.Kind;

/**
 * 삭제 대기열(V22)과 purger: 실패는 남겨 두고 늦춰 다시, 되살아난 key 는 지우지 않음, 접두어는 그 아래 할 일까지 끝냄.
 * 실제 Postgres, 스토리지는 호출을 기록하는 가짜(실패를 만들 수 있게). 컨텍스트의 주기 sweep 은 이 시험의 행을 건드리지 않게 멀리 미룬다.
 */
@SpringBootTest(properties = {
        "spring.grpc.server.port=0",
        "spatialcam.auth.admin-password=purger-test-admin",
        "spatialcam.auth.jwt-secret=dGVzdC1qd3Qtc2VjcmV0LTAxMjM0NTY3ODlhYmNkZWY=",
        "spatialcam.storage.purge-initial-delay-ms=3600000"
})
@Import({TestcontainersConfiguration.class, S3TestcontainersConfiguration.class})
class StoragePurgerTests {

    @Autowired
    JdbcClient jdbc;

    @Autowired
    StorageDeletions deletions;

    @Autowired
    TransactionTemplate tx;

    private RecordingStorage storage;
    private StoragePurger purger;
    private String prefix;

    @BeforeEach
    void setUp() {
        storage = new RecordingStorage();
        purger = new StoragePurger(deletions, storage, tx);
        prefix = "segments/cam-purge-" + UUID.randomUUID() + "/run-1/";
        // 다른 시험 클래스가 남긴 할 일이 이 purger(가짜 스토리지)로 처리되지 않게 멀리 미룬다
        jdbc.sql("update storage_deletions set next_attempt_at = now() + interval '1 day'").update();
    }

    @Test
    void failedDeletionStaysQueuedAndIsRetriedLater() {
        String key = prefix + "0.ts";
        deletions.enqueue(Kind.SEGMENT, key, false, "segment-run:test/" + prefix);
        storage.failing = true;

        assertThat(purger.purge()).isZero();
        assertThat(attempts(key)).isEqualTo(1);

        storage.failing = false;
        assertThat(purger.purge()).isZero();           // 아직 다시 시도할 때가 아니다(backoff)
        assertThat(attempts(key)).isEqualTo(1);
        assertThat(storage.deleted).isEmpty();

        jdbc.sql("update storage_deletions set next_attempt_at = now() where object_key = ?").param(key).update();
        assertThat(purger.purge()).isEqualTo(1);
        assertThat(storage.deleted).containsExactly(key);
        assertThat(pending(key)).isFalse();
    }

    @Test
    void keyWhoseRowCameBackIsNotDeleted() {
        String key = prefix + "0.ts";
        jdbc.sql("""
                        insert into recording_segments (camera_id, run_id, segment_index, start_wall_ms, end_wall_ms,
                                                        segment_end, content_type, total_bytes, object_key)
                        values (?, 'run-1', 0, 1000, 2000, 1, 'video/mp2t', 10, ?)
                        """).params("cam-purge-" + UUID.randomUUID(), key).update();
        deletions.enqueue(Kind.SEGMENT, key, false, null);
        deletions.enqueue(Kind.SEGMENT, prefix, true, null);   // 그 run 에 조각이 다시 생겼다 — 접두어도 지우면 안 된다

        assertThat(purger.purge()).isEqualTo(2);

        assertThat(storage.deleted).isEmpty();
        assertThat(storage.deletedPrefixes).isEmpty();
        assertThat(pending(key)).isFalse();
        assertThat(pending(prefix)).isFalse();
    }

    @Test
    void prefixDeletionAlsoFinishesTheKeysUnderIt() {
        deletions.enqueue(Kind.SEGMENT, prefix + "0.ts", false, null);
        deletions.enqueue(Kind.SEGMENT, prefix + "1.ts", false, null);
        deletions.enqueue(Kind.SEGMENT, prefix, true, null);

        purger.purge();

        assertThat(storage.deletedPrefixes).containsExactly(prefix);
        assertThat(storage.deleted).isEmpty();   // 접두어가 먼저 처리돼 key 별 호출이 필요 없다
        assertThat(jdbc.sql("select count(*) from storage_deletions where starts_with(object_key, ?)").param(prefix)
                .query(Integer.class).single()).isZero();
    }

    @Test
    void enqueueIsIdempotentAndMakesTheKeyDueAgain() {
        String key = prefix + "0.ts";
        deletions.enqueue(Kind.SEGMENT, key, false, null);
        storage.failing = true;
        purger.purge();                                   // 실패 → 뒤로 밀림
        storage.failing = false;

        deletions.enqueue(Kind.SEGMENT, key, false, null);   // 같은 key 를 다시 적으면 바로 시도 대상
        assertThat(purger.purge()).isEqualTo(1);
        assertThat(storage.deleted).containsExactly(key);
    }

    @Test
    void backoffDoublesUpToTheCap() {
        assertThat(StoragePurger.backoff(0)).isEqualTo(Duration.ofSeconds(30));
        assertThat(StoragePurger.backoff(1)).isEqualTo(Duration.ofSeconds(60));
        assertThat(StoragePurger.backoff(3)).isEqualTo(Duration.ofSeconds(240));
        assertThat(StoragePurger.backoff(50)).isEqualTo(Duration.ofSeconds(StoragePurger.RETRY_MAX_SEC));
    }

    private int attempts(String key) {
        return jdbc.sql("select attempts from storage_deletions where object_key = ?").param(key).query(Integer.class).single();
    }

    private boolean pending(String key) {
        return jdbc.sql("select exists (select 1 from storage_deletions where object_key = ?)").param(key)
                .query(Boolean.class).single();
    }

    /** 삭제 호출만 기록한다. failing 이면 삭제가 스토리지 장애처럼 실패한다. */
    static class RecordingStorage implements ObjectStorage {
        final List<String> deleted = new ArrayList<>();
        final List<String> deletedPrefixes = new ArrayList<>();
        volatile boolean failing;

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
            deleted.add(key);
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
