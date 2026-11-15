package com.spatialcam.server.auth;

import com.nimbusds.jose.jwk.source.ImmutableSecret;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.*;

import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;
import java.security.SecureRandom;
import java.util.Base64;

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

    @Bean
    JwtDecoder jwtDecoder(SecretKey jwtSigningKey, AuthProperties props){
        NimbusJwtDecoder decoder = NimbusJwtDecoder.withSecretKey(jwtSigningKey)
                .macAlgorithm(MacAlgorithm.HS256)
                .build();

        // 기본 검증 (exp/nbf, 60 s 오차 허용) + iss 일치
        decoder.setJwtValidator(JwtValidators.createDefaultWithIssuer(props.issuer()));
        return decoder;
    }
}
