package com.spatialcam.server.camera;

import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.spatialcam.server.auth.AttemptLimiter;
import com.spatialcam.server.auth.UserAccount;
import com.spatialcam.server.auth.UserStore;
import com.spatialcam.server.common.ConflictException;
import com.spatialcam.server.common.Identifiers;
import com.spatialcam.server.common.InvalidRequestException;
import com.spatialcam.server.common.LogSafe;

/**
 * 카메라 업무: 출고(운영자), 등록 claim·목록(사용자).
 *
 * <p>기기 비밀번호는 출고 때 서버가 무작위로 만들고 응답으로 <b>한 번만</b> 보여 준다(기기에 인쇄). 서버에는 bcrypt 해시만
 * 남는다 — 초기 관리자 비밀번호를 만드는 방식(AdminBootstrap)과 같다. 이 값은 claim, 비밀번호 찾기, 이후 엣지 gRPC 인증
 * (엣지 보안 단계)의 증거가 된다.
 *
 * <p>claim 실패는 이유(없는 카메라 / 틀린 기기 비밀번호 / 이미 다른 사람 것)를 구분하지 않는다 — 응답도 같고, 없는
 * 카메라에도 더미 해시로 BCrypt 를 돌려 시간도 같다. 다른 사람이 어떤 camera_id 가 존재하는지, 주인이 있는지를 알아낼 수 없게.
 */
@Slf4j
@Service
public class CameraService {

    /**
     * 엣지 CAMERA_ID 도 이 형식이어야 출고할 수 있다. gRPC 기기 인증(device 패키지)도 이 형식이 아닌 x-camera-id 를 bcrypt 없이
     * 거부한다 — 출고될 수 없는 값이라 존재 여부를 흘리지 않는다.
     */
    public static final Pattern CAMERA_ID = Pattern.compile("[A-Za-z0-9._:-]{1,64}");
    /** 18바이트 = base64url 24자 (≈144 bit). 사람이 스티커를 보고 입력하는 값이라 길이와 강도의 타협. */
    static final int SECRET_BYTES = 18;
    static final String CLAIM_FAILED = "invalid camera id or device secret";
    /**
     * 겹침 거부 문구 — 겹친 상대 id 를 싣지 않는다. 출고는 운영자 전용이라 존재를 숨길 상대가 없지만(중복 409 와 같은 판단),
     * 응답·로그가 다른 집 카메라 id 를 되풀이하지 않게 둔다.
     */
    static final String OVERLAP_DETAIL = "cameraId must not extend, or be extended by, an existing camera id at a '-' "
            + "boundary (edge event ids are \"<camera_id>-...\"); choose another id";

    private final CameraStore store;
    private final UserStore users;
    private final PasswordEncoder passwordEncoder;
    private final AttemptLimiter attempts;
    private final Clock clock;
    private final SecureRandom random = new SecureRandom();
    private final String dummyHash;

    @Autowired
    public CameraService(CameraStore store, UserStore users, PasswordEncoder passwordEncoder, AttemptLimiter attempts) {
        this(store, users, passwordEncoder, attempts, Clock.systemUTC());
    }

    CameraService(CameraStore store, UserStore users, PasswordEncoder passwordEncoder, AttemptLimiter attempts,
                  Clock clock) {
        this.store = store;
        this.users = users;
        this.passwordEncoder = passwordEncoder;
        this.attempts = attempts;
        this.clock = clock;
        this.dummyHash = passwordEncoder.encode("timing-equalizer-not-a-device-secret");
    }

    /**
     * 출고: camera 행 생성 + 기기 비밀번호 발급. 운영자 전용(SecurityConfig).
     *
     * @throws InvalidRequestException camera_id 형식 (→ 400)
     * @throws ConflictException       이미 출고된 camera_id, 또는 기존 id 와 '-' 경계 접두어 관계(cam-1 ↔ cam-1-2, 양방향 — 엣지
     *                                 event_id 접두어 검사가 두 기기를 가를 수 없다) (→ 409 — 운영자에게는 존재를 숨길 이유가 없다)
     */
    public Provisioned provision(String cameraId) {
        if (cameraId == null || !CAMERA_ID.matcher(cameraId).matches()) {
            throw new InvalidRequestException("cameraId must be 1-64 characters of letters, digits, '.', '_', ':' or '-'");
        }
        byte[] bytes = new byte[SECRET_BYTES];
        random.nextBytes(bytes);
        String secret = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        switch (store.provision(cameraId, passwordEncoder.encode(secret))) {
            case DUPLICATE -> throw new ConflictException("camera already provisioned: " + cameraId);
            case OVERLAPS -> {
                log.info("camera provision refused (overlaps an existing id at '-') camera='{}'", cameraId);
                throw new ConflictException(OVERLAP_DETAIL);
            }
            case CREATED -> { }
        }
        log.info("camera provisioned camera='{}'", cameraId);   // 기기 비밀번호는 로그에 남기지 않는다
        return new Provisioned(cameraId, secret);
    }

    /**
     * 사용자가 기기에 인쇄된 camera_id + 기기 비밀번호로 카메라를 자기 계정에 붙인다.
     *
     * <p>행을 잠그고 확인한 뒤 주인을 지정한다 — 두 사람이 동시에 같은 카메라를 붙이려 해도 한 명만 성공한다.
     * 이미 내 카메라면 성공으로 본다(재시도 안전, 멱등). 해제 기능은 없다: 주인이 바뀌면 새 주인이 이전 주인 가족의
     * 얼굴을 보게 되므로, 해제를 만들 때는 그 카메라의 프로필·후보 삭제와 엣지 갤러리 삭제 전파가 함께 있어야 한다.
     *
     * <p>실패 시도 제한({@link AttemptLimiter}): (userId, cameraId) · userId · IP — 잠겨 있으면 행 잠금·bcrypt 전에 거절. 없는 카메라,
     * 틀린 비밀번호, 남의 카메라 모두 실패로 센다(응답과 같이 구분하지 않는다).
     *
     * @param clientIp 요청한 쪽 주소(forward-headers 로 푼 클라이언트 IP)
     * @throws InvalidRequestException 실패 (이유 구분 없음, → 400)
     * @throws com.spatialcam.server.common.TooManyAttemptsException 잠김 (→ 429)
     */
    @Transactional
    public Claimed claim(String username, String cameraId, String deviceSecret, String clientIp) {
        UserAccount user = users.findByUserName(username)
                .orElseThrow(() -> new InvalidRequestException(CLAIM_FAILED));   // 인증된 사용자라 사실상 없음
        AttemptLimiter.Keys keys = new AttemptLimiter.Keys(Long.toString(user.id()), cameraId, clientIp);
        attempts.check(AttemptLimiter.Scope.CLAIM, keys);
        Optional<CameraStore.CameraRow> row =
                Identifiers.lookupSafe(cameraId) ? store.lockForClaim(cameraId) : Optional.empty();
        String hash = row.map(CameraStore.CameraRow::secretHash).orElse(dummyHash);
        boolean matches = deviceSecret != null && passwordEncoder.matches(deviceSecret, hash);   // 항상 수행
        if (row.isEmpty() || !matches) {
            attempts.failed(AttemptLimiter.Scope.CLAIM, keys);
            log.info("camera claim failed camera='{}' by '{}'", LogSafe.value(cameraId), username);   // 형식 검사 전 입력
            throw new InvalidRequestException(CLAIM_FAILED);
        }

        Long owner = row.get().ownerId();
        // 실제 등록 성공은 쌍(사용자, 카메라)만 지운다 — 대상(userId)은 시도 주체 자신이라, 지우면 한도 직전마다 성공 한 번으로 대상 층을
        // 되돌릴 수 있다. 이미 내 카메라(멱등 재등록)는 아무것도 지우지 않는다(검토 S1: 항상 성공하므로 리셋 수단이 된다)
        if (owner == null) {
            attempts.clearPair(AttemptLimiter.Scope.CLAIM, keys);
            Instant now = clock.instant();
            store.assignOwner(cameraId, user.id(), now);
            log.info("camera claimed camera='{}' by '{}'", cameraId, username);
            return new Claimed(new CameraResult(cameraId, now, row.get().lastSeenAt()), true);
        }
        if (owner == user.id()) {
            return new Claimed(new CameraResult(cameraId, row.get().claimedAt(), row.get().lastSeenAt()), false);
        }
        // 기기 비밀번호는 맞지만 다른 사람 것 — 비밀번호를 아는 사람에게도 "주인이 있다" 는 사실 외엔 알려 줄 게 없다.
        // 실패로 센다: 응답이 같으므로 세는 것도 같아야 잠금 시점으로 "비밀번호는 맞았다" 를 구분하지 못한다
        attempts.failed(AttemptLimiter.Scope.CLAIM, keys);
        log.info("camera claim refused (owned by another user) camera='{}' by '{}'", cameraId, username);
        throw new InvalidRequestException(CLAIM_FAILED);
    }

    @Transactional(readOnly = true)
    public List<CameraResult> list(String username) {
        return users.findByUserName(username)
                .map(u -> store.listByOwner(u.id()).stream()
                        .map(c -> new CameraResult(c.cameraId(), c.claimedAt(), c.lastSeenAt())).toList())
                .orElse(List.of());
    }

    /**
     * 카메라 주인. 실시간 신호(SSE)를 누구에게 보낼지 정할 때 쓴다 — 주인 없는 카메라의 신호는 아무에게도 가지 않는다.
     */
    @Transactional(readOnly = true)
    public Optional<Long> ownerOf(String cameraId) {
        return cameraId == null ? Optional.empty() : store.ownerOf(cameraId);
    }

    /** @param deviceSecret 평문 — 이 응답에서 한 번만 존재한다 */
    public record Provisioned(String cameraId, String deviceSecret) {
    }

    /**
     * 서비스 결과 (저장 모델 CameraStore.Camera 와 분리 — 컨트롤러는 저장 계층 타입을 모른다).
     *
     * @param lastSeenAt 기기가 마지막으로 gRPC 인증에 성공한 시각(기기마다 1분에 한 번 갱신). null = 한 번도 안 옴. 마지막 "활동"
     *                   이지 생존 신호가 아니다 — 엣지는 사건이 있을 때만 호출한다
     */
    public record CameraResult(String cameraId, Instant claimedAt, Instant lastSeenAt) {
    }

    /** @param newlyClaimed false = 이미 내 카메라였음 */
    public record Claimed(CameraResult camera, boolean newlyClaimed) {
    }
}
