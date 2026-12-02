package com.spatialcam.server.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;

import org.junit.jupiter.api.Test;

import com.spatialcam.server.common.TooManyAttemptsException;

/** 시도 제한의 시간·상한 동작(고정 시계). HTTP 계약과 경로별 연결은 AttemptLimitApiTests. */
class AttemptLimiterTests {

    private static final AttemptLimiter.Scope LOGIN = AttemptLimiter.Scope.LOGIN;
    private static final Duration WINDOW = Duration.ofMinutes(15);
    private static final Duration LOCKOUT = Duration.ofMinutes(15);

    private final MutableClock clock = new MutableClock(Instant.parse("2026-12-02T03:00:00Z"));

    private static AttemptProperties properties(int pair, int subject, int ip, int maxEntries) {
        AttemptProperties.Scope scope = new AttemptProperties.Scope(new AttemptProperties.Limit(pair, WINDOW),
                new AttemptProperties.Limit(subject, WINDOW), new AttemptProperties.Limit(ip, WINDOW), LOCKOUT);
        return new AttemptProperties(scope, scope, scope, maxEntries);
    }

    private final AttemptLimiter limiter = new AttemptLimiter(properties(3, 10, 30, 1000), clock);

    private static AttemptLimiter.Keys keys(String user, String ip) {
        return new AttemptLimiter.Keys(user, ip, ip);
    }

    private void fail(AttemptLimiter.Keys k, int times) {
        for (int i = 0; i < times; i++) {
            limiter.check(LOGIN, k);
            limiter.failed(LOGIN, k);
        }
    }

    @Test
    void theWindowIsFixedFromTheFirstFailure() {
        AttemptLimiter.Keys alice = keys("alice", "203.0.113.1");
        fail(alice, 2);
        clock.advance(WINDOW);                                   // 창이 끝났다 — 새로 센다
        fail(alice, 2);

        assertThatCode(() -> limiter.check(LOGIN, alice)).doesNotThrowAnyException();
    }

    @Test
    void theLockLastsTheLockoutAndRetryAfterRoundsUp() {
        AttemptLimiter.Keys alice = keys("alice", "203.0.113.1");
        fail(alice, 3);

        clock.advance(Duration.ofMillis(1_500));
        assertThatThrownBy(() -> limiter.check(LOGIN, alice)).isInstanceOfSatisfying(TooManyAttemptsException.class,
                e -> assertThat(e.retryAfterSeconds()).isEqualTo(899));   // 898.5 초 → 올림

        clock.advance(LOCKOUT.minusMillis(1_500));
        assertThatCode(() -> limiter.check(LOGIN, alice)).doesNotThrowAnyException();
        fail(alice, 2);                                          // 잠금이 끝나면 카운터도 새로 시작
        assertThatCode(() -> limiter.check(LOGIN, alice)).doesNotThrowAnyException();
    }

    @Test
    void failuresDuringTheLockDoNotExtendIt() {
        AttemptLimiter.Keys alice = keys("alice", "203.0.113.1");
        fail(alice, 3);
        clock.advance(Duration.ofMinutes(10));
        limiter.failed(LOGIN, alice);                            // check 와 동시에 들어와 bcrypt 까지 간 요청

        clock.advance(Duration.ofMinutes(5));
        assertThatCode(() -> limiter.check(LOGIN, alice)).doesNotThrowAnyException();
    }

    @Test
    void keysAreExactAndBounded() {
        // 조회가 정확히 일치라 키도 입력 그대로 — "alice" 의 성공이 "Alice" 의 카운터를 지우지 못한다(검토 M1)
        AttemptLimiter.Keys victim = keys("Alice", "203.0.113.1");
        fail(victim, 2);
        limiter.succeeded(LOGIN, keys("alice", "203.0.113.1"));
        fail(victim, 1);

        assertThatThrownBy(() -> limiter.check(LOGIN, victim)).isInstanceOf(TooManyAttemptsException.class);
        assertThatCode(() -> limiter.check(LOGIN, keys("alice", "203.0.113.1"))).doesNotThrowAnyException();
        assertThat(AttemptLimiter.keyPart("x".repeat(10_000))).hasSize(AttemptLimiter.MAX_KEY_CHARS);
        assertThat(AttemptLimiter.keyPart(null)).isEmpty();
    }

    @Test
    void clearPairKeepsTheSubjectCounter() {
        AttemptLimiter limits = new AttemptLimiter(properties(3, 3, 30, 1000), clock);
        for (int i = 0; i < 2; i++) {
            limits.failed(LOGIN, keys("user-7", "cam-" + i));
        }
        limits.clearPair(LOGIN, keys("user-7", "cam-0"));
        limits.failed(LOGIN, keys("user-7", "cam-9"));            // 대상 3번째 실패 — 쌍을 지워도 대상은 그대로 셌다

        assertThatThrownBy(() -> limits.check(LOGIN, keys("user-7", "cam-new"))).isInstanceOf(TooManyAttemptsException.class);
    }

    @Test
    void concurrentFailuresAreAllCounted() throws Exception {
        AttemptLimiter limits = new AttemptLimiter(properties(800, 10_000, 10_000, 1000), clock);
        AttemptLimiter.Keys k = keys("alice", "203.0.113.1");
        int threads = 8;
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(threads);
        java.util.concurrent.CountDownLatch start = new java.util.concurrent.CountDownLatch(1);
        java.util.List<java.util.concurrent.Future<?>> done = new java.util.ArrayList<>();
        for (int t = 0; t < threads; t++) {
            done.add(pool.submit(() -> {
                start.await();
                for (int i = 0; i < 100; i++) {                  // 8 × 100 = 800 — 하나라도 잃으면 잠기지 않는다
                    limits.failed(LOGIN, k);
                }
                return null;
            }));
        }
        start.countDown();
        for (java.util.concurrent.Future<?> f : done) {
            f.get();
        }
        pool.shutdown();

        assertThatThrownBy(() -> limits.check(LOGIN, k)).isInstanceOf(TooManyAttemptsException.class);
    }

    @Test
    void logValuesDropControlCharactersAndAreBounded() {
        assertThat(com.spatialcam.server.common.LogSafe.value("cam-1\r\nINFO forged\u001b[31m​"))
                .isEqualTo("cam-1??INFO forged?[31m?");
        assertThat(com.spatialcam.server.common.LogSafe.value("x".repeat(500))).hasSize(65).endsWith("…");
        assertThat(com.spatialcam.server.common.LogSafe.value(null)).isEmpty();
    }

    @Test
    void scopesCountSeparately() {
        AttemptLimiter.Keys k = keys("cam-1", "203.0.113.1");
        fail(k, 3);

        assertThatCode(() -> limiter.check(AttemptLimiter.Scope.RECOVERY, k)).doesNotThrowAnyException();
    }

    @Test
    void theCounterMapIsBoundedAndKeepsLockedCountersLongest() {
        AttemptLimiter bounded = new AttemptLimiter(properties(3, 10, 30, 1000), clock);
        AttemptLimiter.Keys victim = keys("locked-user", "198.51.100.1");
        for (int i = 0; i < 3; i++) {
            bounded.failed(LOGIN, victim);
        }
        for (int i = 0; i < 2_000; i++) {                        // 아이디·IP 를 바꿔 가며 카운터를 늘리는 공격
            clock.advance(Duration.ofMillis(1));
            bounded.failed(LOGIN, keys("user-" + i, "10.0." + (i / 250) + "." + (i % 250)));
        }

        assertThat(bounded.size()).isLessThanOrEqualTo(1000);
        assertThatThrownBy(() -> bounded.check(LOGIN, victim)).isInstanceOf(TooManyAttemptsException.class);
    }

    @Test
    void invalidSettingsFailFast() {
        assertThatThrownBy(() -> new AttemptProperties.Limit(0, WINDOW)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new AttemptProperties.Limit(1, Duration.ZERO)).isInstanceOf(IllegalArgumentException.class);
        AttemptProperties.Limit ok = new AttemptProperties.Limit(1, WINDOW);
        assertThatThrownBy(() -> new AttemptProperties.Scope(ok, ok, ok, Duration.ZERO))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> properties(3, 10, 30, 999)).isInstanceOf(IllegalArgumentException.class);
    }

    private static final class MutableClock extends Clock {
        private Instant now;

        MutableClock(Instant now) {
            this.now = now;
        }

        void advance(Duration d) {
            now = now.plus(d);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }
}
