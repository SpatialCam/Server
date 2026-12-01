package com.spatialcam.server.device;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;

/**
 * last_seen_at 쓰기 빈도 제한: 기기마다 간격에 한 번만 DB 에 간다(1차 메모리, 2차 조건부 UPDATE 는 DeviceCredentialStoreTests).
 * 실패는 수신을 막지 않고, 실패했다고 매 호출마다 다시 두드리지도 않는다.
 */
class LastSeenRecorderTests {

    static final Duration INTERVAL = Duration.ofSeconds(60);
    static final Instant T0 = Instant.parse("2026-12-01T03:00:00Z");

    final AtomicLong nanos = new AtomicLong(5_000_000_000L);
    final RecordingStore store = new RecordingStore();
    final LastSeenRecorder recorder = new LastSeenRecorder(store, INTERVAL, Clock.fixed(T0, ZoneOffset.UTC), nanos::get);

    @Test
    void writesAtMostOncePerIntervalPerCamera() {
        recorder.seen("cam-a");
        recorder.seen("cam-a");
        recorder.seen("cam-b");                                     // 기기마다 따로
        nanos.addAndGet(INTERVAL.toNanos() - 1);
        recorder.seen("cam-a");

        assertThat(store.writes).containsExactly("cam-a", "cam-b");

        nanos.addAndGet(1);
        recorder.seen("cam-a");
        assertThat(store.writes).containsExactly("cam-a", "cam-b", "cam-a");
    }

    @Test
    void failuresAreSwallowedAndRetriedOnlyAfterTheInterval() {
        store.failure = new DataAccessResourceFailureException("db down");

        recorder.seen("cam-a");                                     // 예외가 새지 않는다 — 수신을 막지 않음
        recorder.seen("cam-a");
        assertThat(store.attempts).isEqualTo(1);                    // 실패했다고 매 호출 다시 가지 않는다

        store.failure = null;
        nanos.addAndGet(INTERVAL.toNanos());
        recorder.seen("cam-a");
        assertThat(store.writes).containsExactly("cam-a");
    }

    static final class RecordingStore implements DeviceCredentialStore {

        final List<String> writes = new CopyOnWriteArrayList<>();
        volatile int attempts;
        volatile RuntimeException failure;

        @Override
        public Optional<String> secretHash(String cameraId) {
            return Optional.empty();
        }

        @Override
        public boolean touchLastSeen(String cameraId, Instant now, Duration minInterval) {
            attempts++;
            assertThat(now).isEqualTo(T0);
            assertThat(minInterval).isEqualTo(INTERVAL);
            if (failure != null) {
                throw failure;
            }
            writes.add(cameraId);
            return true;
        }
    }
}
