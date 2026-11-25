package com.spatialcam.server.auth;

import java.time.Clock;
import java.util.Optional;
import java.util.regex.Pattern;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;

import com.spatialcam.server.common.ConflictException;
import com.spatialcam.server.common.InvalidRequestException;

/**
 * 계정 업무: 로그인(아이디·비밀번호 확인 → 토큰 발급), 가입.
 *
 * <p>로그인에서는 없는 아이디와 틀린 비밀번호를 <b>구분할 수 없게</b> 한다: 응답이 같고, 걸리는 시간도 같다.
 * 없는 아이디일 때도 미리 만든 더미 해시로 BCrypt 비교를 수행한다 — 안 하면 "없는 아이디는 즉시,
 * 있는 아이디는 ~100 ms" 차이로 계정 존재 여부가 새어 나간다(user enumeration).
 * 가입은 "이미 있는 아이디" 를 알려 줄 수밖에 없다(이메일 인증 없이 숨길 방법이 없음) — 허용하고 문서화.
 */
@Slf4j
@Service
public class AuthService {

    /** 3~32자, 영문·숫자·_·- . 대소문자 구분 (Alice ≠ alice — 사칭 방지는 범위 밖, 사용자 결정). */
    static final Pattern USERNAME = Pattern.compile("[A-Za-z0-9_-]{3,32}");
    static final String ROLE_USER = "USER";

    private final UserStore users;
    private final PasswordEncoder passwordEncoder;
    private final TokenService tokens;
    private final Clock clock;
    private final String dummyHash;

    @Autowired
    public AuthService(UserStore users, PasswordEncoder passwordEncoder, TokenService tokens) {
        this(users, passwordEncoder, tokens, Clock.systemUTC());
    }

    AuthService(UserStore users, PasswordEncoder passwordEncoder, TokenService tokens, Clock clock) {
        this.users = users;
        this.passwordEncoder = passwordEncoder;
        this.tokens = tokens;
        this.clock = clock;
        this.dummyHash = passwordEncoder.encode("timing-equalizer-not-a-password");
    }

    /** @return 인증 실패면 empty */
    public Optional<TokenService.IssuedToken> login(String username, String password){
        Optional<UserAccount> user = users.findByUserName(username);
        String hash = user.map(UserAccount::passwordHash).orElse(dummyHash);
        boolean matches = passwordEncoder.matches(password, hash); // 계정 유무와 무관하게 항상 수행
        if(user.isEmpty() || !matches){
            log.info("login failed for username='{}'", username);
            return Optional.empty();
        }
        log.info("login ok username='{}'", username);
        return Optional.of(tokens.issue(user.get()));
    }

    /**
     * 공개 가입. 역할은 항상 USER — 요청에 무엇이 오든 서버가 정한다 (요청 필드를 그대로 저장하다 권한이 올라가는
     * mass assignment 를 구조적으로 막는다: 이 메서드는 role 을 인자로 받지 않는다).
     *
     * <p>토큰은 발급하지 않는다 — 쿠키 발급 경로를 로그인 하나로 유지한다 (대시보드는 이어서 로그인을 호출).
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
}
