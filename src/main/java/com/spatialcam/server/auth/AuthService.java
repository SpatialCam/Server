package com.spatialcam.server.auth;

import lombok.extern.slf4j.Slf4j;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;

import java.util.Optional;

/**
 * 아이디·비밀번호 확인 → 토큰 발급.
 *
 * <p>없는 아이디와 틀린 비밀번호를 <b>구분할 수 없게</b> 한다: 응답이 같고, 걸리는 시간도 같다.
 * 없는 아이디일 때도 미리 만든 더미 해시로 BCrypt 비교를 수행한다 — 안 하면 "없는 아이디는 즉시,
 * 있는 아이디는 ~100 ms" 차이로 계정 존재 여부가 새어 나간다(user enumeration).
 */

@Slf4j
@Service
public class AuthService {
    private final UserStore users;
    private final PasswordEncoder passwordEncoder;
    private final TokenService tokens;
    private final String dummyHash;

    public AuthService(UserStore users, PasswordEncoder passwordEncoder, TokenService tokens) {
        this.users = users;
        this.passwordEncoder = passwordEncoder;
        this.tokens = tokens;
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
}
