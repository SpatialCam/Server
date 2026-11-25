package com.spatialcam.server.auth;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;

import java.security.SecureRandom;
import java.time.Instant;
import java.util.Base64;

/**
 * 사용자가 한 명도 없으면 초기 관리자를 만든다 (회원가입 API 없음 — 1인 가정용 시스템).
 *
 * <p>비밀번호가 설정되지 않았으면 기본값("admin" 같은)을 쓰지 않고 임의 생성해 로그에 한 번만 보여 준다.
 * 누구나 아는 기본 비밀번호로 서버가 뜨는 상황을 원천적으로 막기 위해서다.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class AdminBootstrap implements ApplicationRunner {
    private final UserStore users;
    private final PasswordEncoder passwordEncoder;
    private final AuthProperties props;

    @Override
    public void run(ApplicationArguments args) throws Exception {
        if (users.count() > 0) {
            return;
        }
        String password = props.adminPassword();
        boolean generated = password == null || password.isBlank();
        if (generated) {
            byte[] random = new byte[18];
            new SecureRandom().nextBytes(random);
            password = Base64.getUrlEncoder().withoutPadding().encodeToString(random);
        }
        // 초기 관리자는 가입 절차를 거치지 않는다: 개인정보 동의 없음(얼굴 데이터 접근 권한도 없음 — 4d-1c), 정책 검사 없음
        NewUser admin = new NewUser(props.adminUsername(), passwordEncoder.encode(password), "ADMIN",
                null, Instant.now());
        if(users.insertIfAbsent(admin)){
            if(generated){
                log.warn("created initial admin '{}' with generated password: {}  "
                        + "(shown once — set ADMIN_PASSWORD to choose it)", props.adminUsername(), password);
            } else {
                log.info("created initial admin '{}'", props.adminUsername());
            }
        }
    }
}
