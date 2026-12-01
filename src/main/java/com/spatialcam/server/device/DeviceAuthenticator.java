package com.spatialcam.server.device;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;

import com.spatialcam.server.camera.CameraService;

/**
 * 엣지 기기 자격 증명(camera_id + 기기 비밀번호) 검증 — design/edge/grpc_security.md 1절 1번, 사용자 결정 B·C.
 *
 * <ol>
 *   <li><b>형식 검사</b>(bcrypt 없이 거부): camera_id 가 출고 형식({@link CameraService#CAMERA_ID})이 아니거나, 비밀번호가 비었거나
 *       0x21–0x7E 밖의 문자이거나 72자를 넘으면. 출고될 수 없는 값이라 빨리 거부해도 존재 여부를 흘리지 않는다. 72자 상한은
 *       bcrypt 가 72바이트를 넘는 입력을 거부(또는 잘라서 비교)하기 때문.</li>
 *   <li><b>DB 의 현재 해시</b>를 호출마다 PK 로 읽는다. DB 오류는 그대로 던진다 — 호출자가 일시 장애(UNAVAILABLE)로 낸다.</li>
 *   <li><b>캐시</b>: (camera_id, SHA-256(비밀번호)) → 그때 검증한 해시. 지금 해시와 같을 때만 hit — 비밀번호가 바뀌면(교체 API 는
 *       후속) 따로 무효화하지 않아도 즉시 빗나간다. TTL 은 메모리·평문 수명 상한일 뿐. 키를 해시로 둬 평문 비밀번호가 heap 에
 *       오래 남지 않게 한다. 실패는 캐시하지 않는다.</li>
 *   <li><b>bcrypt</b>: 없는 camera_id 도 더미 해시로 한 번 돌린다(claim 과 같은 방식 — 응답 시간으로 존재 여부를 알 수 없게).
 *       동시 검사 수 상한을 넘어 기다려도 자리가 없으면 {@link Outcome#OVERLOADED} — 실패 홍수가 CPU 를 다 쓰지 못하게.
 *       정상 기기는 캐시 hit 라 상한에 걸리지 않는다.</li>
 * </ol>
 *
 * <p>비밀번호는 로그·예외·반환값 어디에도 넣지 않는다. 사람 계정·JWT 와는 아무 것도 공유하지 않는다(PasswordEncoder 알고리즘만).
 */
@Component
public class DeviceAuthenticator {

    private static final Logger log = LoggerFactory.getLogger(DeviceAuthenticator.class);

    /** bcrypt 입력 상한(바이트). 비밀번호는 ASCII 만 허용하므로 글자 수 = 바이트 수. */
    static final int MAX_SECRET_LENGTH = 72;

    /** 검증 결과. 이유(없는 기기 / 틀린 비밀번호 / 형식)는 구분하지 않는다 — 응답도 같다. */
    public enum Outcome { AUTHENTICATED, REJECTED, OVERLOADED }

    private final DeviceCredentialStore store;
    private final PasswordEncoder passwordEncoder;
    private final DeviceAuthProperties properties;
    private final LongSupplier nanoTime;
    private final Semaphore checks;
    private final String dummyHash;
    private final ConcurrentHashMap<String, Verified> cache = new ConcurrentHashMap<>();

    @Autowired
    public DeviceAuthenticator(DeviceCredentialStore store, PasswordEncoder passwordEncoder,
                               DeviceAuthProperties properties) {
        this(store, passwordEncoder, properties, System::nanoTime);
    }

    DeviceAuthenticator(DeviceCredentialStore store, PasswordEncoder passwordEncoder, DeviceAuthProperties properties,
                        LongSupplier nanoTime) {
        this.store = store;
        this.passwordEncoder = passwordEncoder;
        this.properties = properties;
        this.nanoTime = nanoTime;
        this.checks = new Semaphore(properties.maxConcurrentChecks(), true);
        this.dummyHash = passwordEncoder.encode("timing-equalizer-not-a-device-secret");
    }

    /**
     * @param cameraId x-camera-id (없으면 null)
     * @param secret   x-device-secret (없으면 null)
     * @throws org.springframework.dao.DataAccessException DB 를 읽지 못함 — 호출자가 일시 장애로 낸다
     */
    public Outcome authenticate(String cameraId, String secret) {
        if (!wellFormedCameraId(cameraId) || !wellFormedSecret(secret)) {
            return Outcome.REJECTED;
        }
        Optional<String> hash = store.secretHash(cameraId);
        String key = cacheKey(cameraId, secret);
        if (hash.isPresent() && cacheHit(key, hash.get())) {
            return Outcome.AUTHENTICATED;
        }
        boolean matches;
        try {
            if (!checks.tryAcquire(properties.checkWait().toNanos(), TimeUnit.NANOSECONDS)) {
                return Outcome.OVERLOADED;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Outcome.OVERLOADED;
        }
        try {
            matches = passwordEncoder.matches(secret, hash.orElse(dummyHash));   // 없는 기기도 항상 수행
        } catch (RuntimeException e) {
            // 저장된 해시를 해석할 수 없음(알 수 없는 {id} 등) — 서버 데이터 문제. 값은 남기지 않는다
            log.warn("device secret hash for camera '{}' could not be checked: {}", cameraId, e.getClass().getSimpleName());
            matches = false;
        } finally {
            checks.release();
        }
        if (hash.isPresent() && matches) {
            remember(key, hash.get());
            return Outcome.AUTHENTICATED;
        }
        return Outcome.REJECTED;
    }

    static boolean wellFormedCameraId(String cameraId) {
        return cameraId != null && CameraService.CAMERA_ID.matcher(cameraId).matches();
    }

    static boolean wellFormedSecret(String secret) {
        if (secret == null || secret.isEmpty() || secret.length() > MAX_SECRET_LENGTH) {
            return false;
        }
        for (int i = 0; i < secret.length(); i++) {
            char c = secret.charAt(i);
            if (c < 0x21 || c > 0x7E) {
                return false;
            }
        }
        return true;
    }

    // ---------------------------------------------------------------- 캐시

    private boolean cacheHit(String key, String currentHash) {
        Verified v = cache.get(key);
        if (v == null) {
            return false;
        }
        if (!v.secretHash.equals(currentHash) || nanoTime.getAsLong() - v.expiresAtNanos >= 0) {
            cache.remove(key, v);   // 비밀번호가 바뀌었거나 만료
            return false;
        }
        return true;
    }

    private void remember(String key, String secretHash) {
        long now = nanoTime.getAsLong();
        if (cache.size() >= properties.cacheMaxEntries()) {
            cache.values().removeIf(v -> now - v.expiresAtNanos >= 0);
            if (cache.size() >= properties.cacheMaxEntries()) {
                cache.clear();   // 상한 — 정확성과 무관하므로 비우고 다시 채운다(카메라 수가 적어 드묾)
            }
        }
        cache.put(key, new Verified(secretHash, now + properties.cacheTtl().toNanos()));
    }

    /** 테스트·진단용. */
    int cacheSize() {
        return cache.size();
    }

    private static String cacheKey(String cameraId, String secret) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(secret.getBytes(StandardCharsets.US_ASCII));
            return cameraId + '\n' + HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is required by every JVM", e);
        }
    }

    private record Verified(String secretHash, long expiresAtNanos) {
    }
}
