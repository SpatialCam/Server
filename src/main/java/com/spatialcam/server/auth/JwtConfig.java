package com.spatialcam.server.auth;

import com.nimbusds.jose.jwk.source.ImmutableSecret;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.*;

import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.List;

/**
 * 자체 발급 JWT (HS256, 대칭키). 발급과 검증을 이 서버 하나가 다 하므로 공개키 체계(RS256)가 필요 없다.
 * 서명·검증은 Spring Security 의 Nimbus 구현을 쓴다 — 암호 코드를 직접 짜지 않는다.
 */
@Slf4j
@Configuration(proxyBeanMethods = false)
public class JwtConfig {

    static final int MIN_KEY_BYTES = 32;

    @Bean
    SecretKey jwtSigningKey(AuthProperties props){
        byte[] key;
        if(props.jwtSecret() == null || props.jwtSecret().isBlank()){
            key = new byte[MIN_KEY_BYTES];
            new SecureRandom().nextBytes(key);
            log.warn("spatialcam.auth.jwt-secret (JWT_SECRET) is not set - using a random key;" +
                    "all issued tokens become invalid on restart. Set it for anything but local dev.");
        } else {
            key = Base64.getDecoder().decode(props.jwtSecret().trim());
            if(key.length < MIN_KEY_BYTES){
                throw new IllegalStateException("spatialcam.auth.jwt-secret must decode to at least "
                + MIN_KEY_BYTES + " bytes, got "+key.length);
            }
        }
        return new SecretKeySpec(key, "HmacSHA256");
    }

    @Bean
    JwtEncoder jwtEncoder(SecretKey jwtSigningKey){
        return new NimbusJwtEncoder(new ImmutableSecret<>(jwtSigningKey));
    }

    /**
     * 검증 순서: 서명(HS256) → 기본(exp/nbf, 60 s 오차) + iss → aud = 로그인 토큰 → uid 있음 → 비밀번호 변경 이후 발급.
     * uid 가 없는 토큰(4d-1c 이전 발급)은 소유 확인을 할 수 없으므로 여기서 거부 — 컨트롤러까지 가서 실패하지 않게.
     * aud 검사가 있어야 같은 키로 서명한 다른 용도의 토큰(비밀번호 재설정 토큰)이 API 에 쓰이지 못한다.
     * aud 가 없는 4d-1 이전 토큰도 여기서 거부된다 — 배포 후 한 번 재로그인.
     */
    @Bean
    JwtDecoder jwtDecoder(SecretKey jwtSigningKey, AuthProperties props, UserStore users){
        NimbusJwtDecoder decoder = NimbusJwtDecoder.withSecretKey(jwtSigningKey)
                .macAlgorithm(MacAlgorithm.HS256)
                .build();

        decoder.setJwtValidator(new DelegatingOAuth2TokenValidator<>(
                JwtValidators.createDefaultWithIssuer(props.issuer()),
                new JwtClaimValidator<List<String>>(JwtClaimNames.AUD,
                        aud -> aud != null && aud.contains(TokenService.ACCESS_AUDIENCE)),
                new JwtClaimValidator<Object>(TokenService.UID_CLAIM, uid -> uid instanceof Number),
                new CredentialsNotChangedValidator(users)));
        return decoder;
    }
}
