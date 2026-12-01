package com.spatialcam.server.device;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.security.crypto.factory.PasswordEncoderFactories;
import org.springframework.security.crypto.password.PasswordEncoder;

import com.spatialcam.server.device.DeviceAuthenticator.Outcome;

/**
 * 기기 자격 증명 검증 (사용자 결정 B·C): 형식 검사 → DB 의 현재 해시 → 캐시 → (상한 안에서) bcrypt.
 * 시간 균등화는 시간을 재지 않고 구조로 증명한다 — 없는 기기에도 bcrypt 가 정확히 한 번 돈다(claim 과 같은 방식).
 */
class DeviceAuthenticatorTests {

    static final String CAMERA = "cam-auth-1";
    static final String SECRET = "Q2hhbmdlTWVQbGVhc2UxMjM0";   // base64url 24자 — 서버 발급 형식

    final PasswordEncoder bcrypt = PasswordEncoderFactories.createDelegatingPasswordEncoder();
    final CountingEncoder encoder = new CountingEncoder(bcrypt);
    final FakeStore store = new FakeStore();
    final AtomicLong nanos = new AtomicLong(1_000_000_000L);

    DeviceAuthenticator authenticator = newAuthenticator(props(Duration.ofMinutes(10), 1024, 2, Duration.ofMillis(200)));

    @Test
    void correctSecretAuthenticatesAndIsCached() {
        store.put(CAMERA, bcrypt.encode(SECRET));

        assertThat(authenticator.authenticate(CAMERA, SECRET)).isEqualTo(Outcome.AUTHENTICATED);
        assertThat(authenticator.authenticate(CAMERA, SECRET)).isEqualTo(Outcome.AUTHENTICATED);

        assertThat(encoder.matches.get()).isEqualTo(1);              // 두 번째는 캐시 hit — bcrypt 없음
        assertThat(store.reads.get()).isEqualTo(2);                  // DB 의 현재 해시는 호출마다 본다(결정 B)
    }

    @Test
    void wrongSecretAndUnknownCameraBothRunBcryptExactlyOnce() {
        store.put(CAMERA, bcrypt.encode(SECRET));

        assertThat(authenticator.authenticate(CAMERA, "wrong-secret-value")).isEqualTo(Outcome.REJECTED);
        assertThat(encoder.matches.get()).isEqualTo(1);
        assertThat(authenticator.authenticate("cam-unknown", SECRET)).isEqualTo(Outcome.REJECTED);
        assertThat(encoder.matches.get()).isEqualTo(2);              // 없는 기기도 더미 해시로 한 번 — 응답 시간이 같다

        // 실패는 캐시하지 않는다
        assertThat(authenticator.authenticate(CAMERA, "wrong-secret-value")).isEqualTo(Outcome.REJECTED);
        assertThat(encoder.matches.get()).isEqualTo(3);
        assertThat(authenticator.cacheSize()).isZero();
    }

    @Test
    void malformedCredentialsAreRejectedWithoutTouchingTheDatabaseOrBcrypt() {
        for (String[] c : List.of(
                new String[] {null, SECRET},
                new String[] {CAMERA, null},
                new String[] {"", SECRET},
                new String[] {CAMERA, ""},
                new String[] {"has space", SECRET},                 // 출고될 수 없는 camera_id
                new String[] {"x".repeat(65), SECRET},
                new String[] {CAMERA, "has space"},                 // 0x20 은 범위 밖
                new String[] {CAMERA, "비밀번호"},                   // 비 ASCII
                new String[] {CAMERA, "a".repeat(73)}               // bcrypt 72바이트 상한 초과
        )) {
            assertThat(authenticator.authenticate(c[0], c[1])).as("%s / %s", c[0], c[1] == null ? null : c[1].length())
                    .isEqualTo(Outcome.REJECTED);
        }
        assertThat(store.reads.get()).isZero();
        assertThat(encoder.matches.get()).isZero();
    }

    @Test
    void seventyTwoCharacterSecretIsStillChecked() {
        String longest = "a".repeat(72);
        store.put(CAMERA, bcrypt.encode(longest));

        assertThat(authenticator.authenticate(CAMERA, longest)).isEqualTo(Outcome.AUTHENTICATED);
    }

    /** 결정 B: 비밀번호가 바뀌면(교체 API 는 후속) 캐시를 따로 지우지 않아도 즉시 옛 비밀번호가 통하지 않는다. */
    @Test
    void changedSecretInvalidatesTheCacheImmediately() {
        store.put(CAMERA, bcrypt.encode(SECRET));
        authenticator.authenticate(CAMERA, SECRET);

        String rotated = "Um90YXRlZFNlY3JldDU2Nzg5";
        store.put(CAMERA, bcrypt.encode(rotated));

        assertThat(authenticator.authenticate(CAMERA, SECRET)).isEqualTo(Outcome.REJECTED);
        assertThat(authenticator.authenticate(CAMERA, rotated)).isEqualTo(Outcome.AUTHENTICATED);

        store.remove(CAMERA);                                        // 폐기(행 삭제)도 즉시
        assertThat(authenticator.authenticate(CAMERA, rotated)).isEqualTo(Outcome.REJECTED);
    }

    @Test
    void cacheEntriesExpireAfterTheTtl() {
        store.put(CAMERA, bcrypt.encode(SECRET));
        authenticator.authenticate(CAMERA, SECRET);

        nanos.addAndGet(Duration.ofMinutes(10).toNanos());
        assertThat(authenticator.authenticate(CAMERA, SECRET)).isEqualTo(Outcome.AUTHENTICATED);
        assertThat(encoder.matches.get()).isEqualTo(2);
    }

    @Test
    void cacheSizeIsBounded() {
        authenticator = newAuthenticator(props(Duration.ofMinutes(10), 2, 2, Duration.ofMillis(200)));
        for (int i = 0; i < 5; i++) {
            store.put("cam-" + i, bcrypt.encode(SECRET));
            assertThat(authenticator.authenticate("cam-" + i, SECRET)).isEqualTo(Outcome.AUTHENTICATED);
            assertThat(authenticator.cacheSize()).isLessThanOrEqualTo(2);
        }
    }

    /** 결정 C: bcrypt 동시 검사 수가 차면 기다리다 OVERLOADED(→ RESOURCE_EXHAUSTED). 캐시 hit 는 상한과 무관. */
    @Test
    void saturatedChecksAreOverloadedButCachedDevicesStillPass() throws Exception {
        authenticator = newAuthenticator(props(Duration.ofMinutes(10), 1024, 1, Duration.ofMillis(100)));
        store.put(CAMERA, bcrypt.encode(SECRET));
        authenticator.authenticate(CAMERA, SECRET);                  // 캐시에 올림

        CountDownLatch inside = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        encoder.block = () -> {
            inside.countDown();
            await(release);
        };
        CompletableFuture<Outcome> slow = CompletableFuture.supplyAsync(() -> authenticator.authenticate("cam-x", SECRET));
        assertThat(inside.await(5, TimeUnit.SECONDS)).isTrue();      // 유일한 자리를 차지함

        assertThat(authenticator.authenticate("cam-y", SECRET)).isEqualTo(Outcome.OVERLOADED);
        assertThat(authenticator.authenticate(CAMERA, SECRET)).isEqualTo(Outcome.AUTHENTICATED);   // 캐시 hit

        release.countDown();
        assertThat(slow.get(5, TimeUnit.SECONDS)).isEqualTo(Outcome.REJECTED);
        encoder.block = null;
        assertThat(authenticator.authenticate("cam-y", SECRET)).isEqualTo(Outcome.REJECTED);   // 자리가 돌아왔다
    }

    @Test
    void databaseErrorsPropagate() {
        store.failure = new DataAccessResourceFailureException("connection refused");

        assertThatThrownBy(() -> authenticator.authenticate(CAMERA, SECRET))
                .isInstanceOf(DataAccessResourceFailureException.class);
        assertThat(encoder.matches.get()).isZero();
    }

    @Test
    void unreadableStoredHashIsRejected() {
        store.put(CAMERA, "{unknown-algo}abc");

        assertThat(authenticator.authenticate(CAMERA, SECRET)).isEqualTo(Outcome.REJECTED);
    }

    @Test
    void invalidSettingsAreRefused() {
        assertThatThrownBy(() -> props(Duration.ZERO, 1, 1, Duration.ZERO)).hasMessageContaining("cache-ttl");
        assertThatThrownBy(() -> props(Duration.ofSeconds(1), 0, 1, Duration.ZERO)).hasMessageContaining("cache-max-entries");
        assertThatThrownBy(() -> props(Duration.ofSeconds(1), 1, 0, Duration.ZERO)).hasMessageContaining("max-concurrent-checks");
        assertThatThrownBy(() -> props(Duration.ofSeconds(1), 1, 1, Duration.ofMillis(-1))).hasMessageContaining("check-wait");
        assertThatThrownBy(() -> new DeviceAuthProperties(true, Duration.ofSeconds(1), 1, 1, Duration.ZERO, Duration.ZERO))
                .hasMessageContaining("last-seen-interval");
    }

    // ---------------------------------------------------------------- helpers

    private DeviceAuthenticator newAuthenticator(DeviceAuthProperties p) {
        DeviceAuthenticator a = new DeviceAuthenticator(store, encoder, p, nanos::get);
        encoder.matches.set(0);
        return a;
    }

    private static DeviceAuthProperties props(Duration ttl, int maxEntries, int concurrent, Duration wait) {
        return new DeviceAuthProperties(true, ttl, maxEntries, concurrent, wait, Duration.ofSeconds(60));
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await(10, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    static final class FakeStore implements DeviceCredentialStore {

        private final Map<String, String> hashes = new ConcurrentHashMap<>();
        final AtomicInteger reads = new AtomicInteger();
        volatile RuntimeException failure;

        void put(String camera, String hash) {
            hashes.put(camera, hash);
        }

        void remove(String camera) {
            hashes.remove(camera);
        }

        @Override
        public Optional<String> secretHash(String cameraId) {
            reads.incrementAndGet();
            if (failure != null) {
                throw failure;
            }
            return Optional.ofNullable(hashes.get(cameraId));
        }

        @Override
        public boolean touchLastSeen(String cameraId, Instant now, Duration minInterval) {
            return false;
        }
    }

    /** matches 호출 수를 세고, 필요하면 검사 도중에 멈춰 동시 상한을 재현한다. */
    static final class CountingEncoder implements PasswordEncoder {

        private final PasswordEncoder delegate;
        final AtomicInteger matches = new AtomicInteger();
        volatile Runnable block;

        CountingEncoder(PasswordEncoder delegate) {
            this.delegate = delegate;
        }

        @Override
        public String encode(CharSequence raw) {
            return delegate.encode(raw);
        }

        @Override
        public boolean matches(CharSequence raw, String encoded) {
            matches.incrementAndGet();
            Runnable b = block;
            if (b != null) {
                b.run();
            }
            return delegate.matches(raw, encoded);
        }
    }
}
