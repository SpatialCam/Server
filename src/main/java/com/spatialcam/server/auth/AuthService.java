package com.spatialcam.server.auth;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Arrays;
import java.util.Base64;
import java.util.Optional;
import java.util.regex.Pattern;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;

import com.spatialcam.server.common.ConflictException;
import com.spatialcam.server.common.Identifiers;
import com.spatialcam.server.common.InvalidRequestException;
import com.spatialcam.server.common.LogSafe;

/**
 * 계정 업무: 로그인, 가입, 비밀번호 찾기(기기 인증 → 재설정 토큰), 비밀번호 재설정, 로그인한 사용자의 비밀번호 변경.
 *
 * <p>로그인·비밀번호 찾기에서는 실패 이유를 <b>구분할 수 없게</b> 한다: 응답이 같고, 걸리는 시간도 같다.
 * 대상이 없을 때도 미리 만든 더미 해시로 BCrypt 비교를 수행한다 — 안 하면 "없으면 즉시, 있으면 ~100 ms" 차이로
 * 계정·카메라 존재 여부가 새어 나간다(enumeration).
 * 가입은 "이미 있는 아이디" 를 알려 줄 수밖에 없다(이메일 인증 없이 숨길 방법이 없음) — 허용하고 문서화.
 *
 * <p>비밀번호 찾기의 신뢰 경계(사용자 결정): 기기 비밀번호를 아는 사람 = 그 기기에 물리적으로 접근한 사람 = 신뢰.
 * 기기 스티커가 계정 복구 수단이므로, 기기 비밀번호는 외부에서 보이지 않는 곳에 인쇄한다는 운영 가정을 둔다.
 */
@Slf4j
@Service
public class AuthService {

    /** 3~32자, 영문·숫자·_·- . 대소문자 구분 (Alice ≠ alice — 사칭 방지는 범위 밖, 사용자 결정). */
    static final Pattern USERNAME = Pattern.compile("[A-Za-z0-9_-]{3,32}");
    static final String ROLE_USER = "USER";
    static final String INVALID_RESET = "reset token is invalid or expired";
    static final String CURRENT_REQUIRED = "current password is required";
    static final String SAME_PASSWORD = "new password must be different from the current password";
    static final String WRONG_CURRENT = "current password is incorrect";

    private final UserStore users;
    private final CameraCredentials cameras;
    private final PasswordEncoder passwordEncoder;
    private final TokenService tokens;
    private final AttemptLimiter attempts;
    private final ApplicationEventPublisher events;
    private final Clock clock;
    private final String dummyHash;

    @Autowired
    public AuthService(UserStore users, CameraCredentials cameras, PasswordEncoder passwordEncoder,
                       TokenService tokens, AttemptLimiter attempts, ApplicationEventPublisher events) {
        this(users, cameras, passwordEncoder, tokens, attempts, events, Clock.systemUTC());
    }

    AuthService(UserStore users, CameraCredentials cameras, PasswordEncoder passwordEncoder, TokenService tokens,
                AttemptLimiter attempts, ApplicationEventPublisher events, Clock clock) {
        this.users = users;
        this.cameras = cameras;
        this.passwordEncoder = passwordEncoder;
        this.tokens = tokens;
        this.attempts = attempts;
        this.events = events;
        this.clock = clock;
        this.dummyHash = passwordEncoder.encode("timing-equalizer-not-a-password");
    }

    /**
     * 실패 시도 제한({@link AttemptLimiter}): (username, IP) · username · IP. 잠겨 있으면 bcrypt 전에 거절, 없는 아이디도 똑같이 센다.
     *
     * @param clientIp 요청한 쪽 주소(nginx 뒤에서는 forward-headers 로 푼 클라이언트 IP)
     * @return 인증 실패면 empty
     * @throws com.spatialcam.server.common.TooManyAttemptsException 잠김 (→ 429)
     */
    public Optional<TokenService.IssuedToken> login(String username, String password, String clientIp){
        AttemptLimiter.Keys keys = new AttemptLimiter.Keys(username, clientIp, clientIp);
        attempts.check(AttemptLimiter.Scope.LOGIN, keys);
        Optional<UserAccount> user = Identifiers.lookupSafe(username) ? users.findByUserName(username) : Optional.empty();
        String hash = user.map(UserAccount::passwordHash).orElse(dummyHash);
        boolean matches = passwordEncoder.matches(password, hash); // 계정 유무와 무관하게 항상 수행
        if(user.isEmpty() || !matches){
            attempts.failed(AttemptLimiter.Scope.LOGIN, keys);
            // 아이디는 남기지 않는다 — 아이디 칸에 비밀번호를 친 경우 그대로 기록된다(검토 nit). 성공 로그의 아이디는 실제 계정 이름
            log.info("login failed");
            return Optional.empty();
        }
        attempts.succeeded(AttemptLimiter.Scope.LOGIN, keys);
        log.info("login ok username='{}'", username);
        return Optional.of(tokens.issue(user.get()));
    }

    /**
     * 공개 가입. 역할은 항상 USER — 요청에 무엇이 오든 서버가 정한다 (요청 필드를 그대로 저장하다 권한이 올라가는
     * mass assignment 를 구조적으로 막는다: 이 메서드는 role 을 인자로 받지 않는다).
     *
     * <p>토큰은 발급하지 않는다 — 쿠키 발급 경로를 로그인으로 유지한다 (대시보드는 이어서 로그인을 호출). 예외는 이미 로그인한
     * 사용자의 비밀번호 변경 하나다({@link #changePassword}).
     *
     * @throws InvalidRequestException 아이디 형식·비밀번호 정책·동의 누락 (→ 400)
     * @throws ConflictException       이미 있는 아이디 (→ 409)
     */
    public void signup(String username, String password, boolean privacyConsent) {
        if (username == null || !USERNAME.matcher(username).matches()) {
            throw new InvalidRequestException("username must be 3-32 characters of letters, digits, '_' or '-'");
        }
        if (!privacyConsent) {
            throw new InvalidRequestException("privacy consent is required");
        }
        PasswordPolicy.check(username, password);

        var now = clock.instant();
        boolean created = users.insertIfAbsent(
                new NewUser(username, passwordEncoder.encode(password), ROLE_USER, now, now));
        if (!created) {
            throw new ConflictException("username is already taken");
        }
        log.info("signup ok username='{}'", username);
    }

    /**
     * 비밀번호 찾기: 내 계정에 붙은 카메라의 아이디 + 기기 비밀번호로 본인임을 증명하면 재설정 토큰(10분)을 준다.
     * 아이디도 잊었을 수 있어 username 을 함께 돌려준다 — 기기 비밀번호를 가진 사람은 어차피 재설정할 수 있으므로
     * 추가로 새는 정보가 아니다.
     *
     * <p>실패 시도 제한: (cameraId, IP) · cameraId · IP — 잠겨 있으면 bcrypt 전에 거절, 없는 카메라도 똑같이 센다.
     *
     * @return 없는 카메라 / 주인 없는 카메라 / 틀린 기기 비밀번호 → 모두 같은 empty (시간도 같음)
     * @throws com.spatialcam.server.common.TooManyAttemptsException 잠김 (→ 429)
     */
    public Optional<Recovery> recover(String cameraId, String deviceSecret, String clientIp) {
        AttemptLimiter.Keys keys = new AttemptLimiter.Keys(cameraId, clientIp, clientIp);
        attempts.check(AttemptLimiter.Scope.RECOVERY, keys);
        Optional<CameraCredentials.ClaimedCamera> camera =
                Identifiers.lookupSafe(cameraId) ? cameras.findClaimed(cameraId) : Optional.empty();
        String hash = camera.map(CameraCredentials.ClaimedCamera::secretHash).orElse(dummyHash);
        boolean matches = deviceSecret != null && passwordEncoder.matches(deviceSecret, hash);   // 항상 수행
        if (camera.isEmpty() || !matches) {
            attempts.failed(AttemptLimiter.Scope.RECOVERY, keys);
            log.info("recovery failed for camera='{}'", LogSafe.value(cameraId));   // 형식 검사 전 입력
            return Optional.empty();
        }
        attempts.succeeded(AttemptLimiter.Scope.RECOVERY, keys);
        String username = camera.get().ownerUsername();
        UserAccount user = users.findByUserName(username).orElseThrow();   // FK 라 주인 행은 반드시 있다
        TokenService.IssuedToken reset = tokens.issueReset(username, fingerprint(user.passwordHash()));
        log.info("recovery ok camera='{}' username='{}'", cameraId, username);
        return Optional.of(new Recovery(username, reset.value(), TokenService.RESET_TTL));
    }

    /**
     * 재설정 토큰으로 새 비밀번호를 정한다. 성공하면 credentials_changed_at 이 갱신돼 <b>그 전에 발급된 로그인 토큰이
     * 모두 무효</b>가 된다 (계정을 빼앗겼다가 되찾는 경우 공격자의 로그인이 끊긴다).
     *
     * <p>1회용: 토큰에는 발급 당시 비밀번호 해시의 지문이 들어 있다. 한 번 바꾸면 해시가 달라져 같은 토큰은 지문 불일치로
     * 거부된다 — 서버에 사용한 토큰 목록을 두지 않고도 1회용이 된다. 동시에 두 번 요청하는 경우는 "현재 해시가 그대로일
     * 때만 교체" 하는 조건부 UPDATE 가 막는다.
     *
     * @throws InvalidRequestException 토큰 무효·만료·이미 사용 (모두 같은 메시지), 또는 새 비밀번호 정책 위반 (→ 400)
     */
    public void resetPassword(String resetToken, String newPassword) {
        TokenService.ResetClaims claims = tokens.verifyReset(resetToken)
                .orElseThrow(() -> new InvalidRequestException(INVALID_RESET));
        UserAccount user = users.findByUserName(claims.username())
                .orElseThrow(() -> new InvalidRequestException(INVALID_RESET));
        if (!MessageDigest.isEqual(bytes(fingerprint(user.passwordHash())), bytes(claims.passwordFingerprint()))) {
            throw new InvalidRequestException(INVALID_RESET);   // 이미 한 번 쓴 토큰 (또는 그 사이 비밀번호가 바뀜)
        }
        // 정책 위반이면 여기서 끝 — 비밀번호가 안 바뀌었으니 같은 토큰으로 다시 시도할 수 있다
        PasswordPolicy.check(user.username(), newPassword);

        boolean updated = users.updatePasswordIfUnchanged(user.username(), user.passwordHash(),
                passwordEncoder.encode(newPassword), revokedFrom(clock.instant()));
        if (!updated) {
            throw new InvalidRequestException(INVALID_RESET);   // 동시에 들어온 다른 요청이 먼저 바꿈
        }
        events.publishEvent(new CredentialsChanged(user.id()));   // 열린 SSE 연결도 닫는다
        log.info("password reset ok username='{}'", user.username());
    }

    /**
     * 비밀번호 변경·재설정이 저장하는 변경 시각 = 다음 초 경계(지금을 초로 내림 + 1 초). 토큰 iat 는 초 단위라, 이렇게 해야
     * 변경한 그 초에 먼저 발급된 토큰까지 무효가 된다(규칙과 대가는 {@link CredentialsNotChangedValidator}).
     */
    static Instant revokedFrom(Instant now) {
        return now.truncatedTo(ChronoUnit.SECONDS).plusSeconds(1);
    }

    /**
     * 로그인한 사용자의 비밀번호 변경. 성공하면 credentials_changed_at 이 갱신돼 <b>그 전에 발급된 로그인 토큰이 모두 무효</b>가
     * 되고(다른 브라우저·기기, 복사된 Bearer 토큰 — 재설정과 같은 규칙), 이 요청에는 새 로그인 토큰을 돌려준다(호출한 세션은 유지).
     *
     * <ul>
     *   <li>입력 검사(빈 값·같은 비밀번호·정책)를 먼저 한다 — 형식이 틀린 요청은 시도로 세지 않고 bcrypt 도 돌리지 않는다.</li>
     *   <li>현재 비밀번호 확인 실패는 <b>로그인 시도 한도(LOGIN scope)를 공유</b>한다(키 = username·IP, 로그인과 같다). 세션을 훔친
     *       사람이 로그인과 변경으로 추측 횟수를 두 배로 늘리지 못한다. 대가: 세션을 가진 사람이 일부러 틀리면 그 계정의 로그인이
     *       잠금 시간 동안 잠긴다 — 이미 유효한 세션이 있어야 하는 일이라 받아들인다(사용자 결정 12-03).</li>
     *   <li>저장은 재설정과 같은 조건부 UPDATE — 확인한 해시가 그대로일 때만 바꾼다(동시 변경은 하나만 성공). 변경 시각은 다음
     *       초 경계({@link #revokedFrom})라 이 초에 먼저 발급된 토큰도 끊기고, 새 토큰은 그 시각으로 발급한다.</li>
     *   <li>성공하면 {@link CredentialsChanged} 를 발행해 이 사용자의 열린 SSE 연결을 모두 닫는다(토큰은 연결을 열 때만 검사하므로
     *       안 닫으면 최대 연결 수명 동안 신호를 계속 받는다). 이 요청을 보낸 창의 연결도 닫히지만, 브라우저는 retry(3 초) 뒤
     *       새 쿠키로 다시 붙는다.</li>
     * </ul>
     *
     * @param username 인증된 토큰의 주인(sub)
     * @return 새 로그인 토큰 (발급 시각 ≥ 변경 시각 → 무효화에 걸리지 않는다)
     * @throws InvalidRequestException 빈 값 · 새 비밀번호 = 현재 · 정책 위반 · 현재 비밀번호 틀림 (→ 400)
     * @throws com.spatialcam.server.common.TooManyAttemptsException 잠김 (→ 429)
     * @throws ConflictException 확인과 저장 사이에 다른 요청이 비밀번호를 바꿈 (→ 409)
     */
    public TokenService.IssuedToken changePassword(String username, String currentPassword, String newPassword,
                                                   String clientIp) {
        if (currentPassword == null || currentPassword.isEmpty()) {
            throw new InvalidRequestException(CURRENT_REQUIRED);
        }
        if (currentPassword.equals(newPassword)) {
            throw new InvalidRequestException(SAME_PASSWORD);
        }
        PasswordPolicy.check(username, newPassword);

        AttemptLimiter.Keys keys = new AttemptLimiter.Keys(username, clientIp, clientIp);
        attempts.check(AttemptLimiter.Scope.LOGIN, keys);
        Optional<UserAccount> user = users.findByUserName(username);
        String hash = user.map(UserAccount::passwordHash).orElse(dummyHash);
        boolean matches = passwordEncoder.matches(currentPassword, hash);   // 항상 수행
        if (user.isEmpty() || !matches) {
            attempts.failed(AttemptLimiter.Scope.LOGIN, keys);
            log.info("password change failed username='{}'", LogSafe.value(username));   // 인증된 토큰의 주인
            throw new InvalidRequestException(WRONG_CURRENT);
        }
        Instant changedAt = revokedFrom(clock.instant());
        boolean updated = users.updatePasswordIfUnchanged(username, user.get().passwordHash(),
                passwordEncoder.encode(newPassword), changedAt);
        if (!updated) {
            throw new ConflictException("password was changed by another request");
        }
        attempts.succeeded(AttemptLimiter.Scope.LOGIN, keys);
        events.publishEvent(new CredentialsChanged(user.get().id()));   // 이 사용자의 열린 SSE 연결을 닫는다
        log.info("password change ok username='{}'", username);
        return tokens.issue(user.get(), changedAt);   // iat = 변경 시각(최대 1 초 미래) — 무효화에 걸리지 않는 첫 시각
    }

    /**
     * 비밀번호 해시의 지문 (SHA-256 앞 16바이트, base64url). 해시 자체를 토큰에 싣지 않는다 — 토큰은 서명됐을 뿐
     * 암호화되지 않아 누구나 내용을 읽을 수 있다. 지문은 "바뀌었는가" 만 알려 준다.
     */
    static String fingerprint(String passwordHash) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(bytes(passwordHash));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(Arrays.copyOf(digest, 16));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is required by the Java platform", e);
        }
    }

    private static byte[] bytes(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    /** @param resetTtl 재설정 토큰 유효 시간 (응답의 expiresIn) */
    public record Recovery(String username, String resetToken, Duration resetTtl) {
    }
}
