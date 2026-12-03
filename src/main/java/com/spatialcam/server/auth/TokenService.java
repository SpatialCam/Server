package com.spatialcam.server.auth;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

import javax.crypto.SecretKey;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtClaimNames;
import org.springframework.security.oauth2.jwt.JwtClaimValidator;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.security.oauth2.jwt.JwtException;
import org.springframework.security.oauth2.jwt.JwtValidators;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.stereotype.Service;

/**
 * 토큰 발급: 로그인 토큰(API 호출용)과 비밀번호 재설정 토큰(재설정 한 번용). 둘 다 같은 키로 서명한 JWT 이고
 * <b>aud 로 용도를 가른다</b> — 로그인 검증기(JwtConfig)는 {@link #ACCESS_AUDIENCE} 만, 재설정 검증은
 * {@link #RESET_AUDIENCE} 만 받는다. 그래서 재설정 토큰으로 API 를 부를 수 없고, 로그인 토큰으로 비밀번호를 바꿀 수 없다.
 *
 * <p>refresh token 을 두지 않는다: 만료(기본 8 h) 후 다시 로그인하는 비용이 작고, refresh token 은 저장·회전·폐기 목록이
 * 필요하다. 대신 비밀번호가 바뀌면 그 전에 발급된 로그인 토큰을 거부한다 ({@link CredentialsNotChangedValidator}).
 */
@Service
public class TokenService {
    /** 로그인 토큰의 aud. */
    public static final String ACCESS_AUDIENCE = "spatialcam-api";
    /** 비밀번호 재설정 토큰의 aud. */
    public static final String RESET_AUDIENCE = "spatialcam-password-reset";
    /** 재설정 토큰 유효 시간 — 기기 인증 직후 바로 재설정 화면으로 가므로 짧게. */
    public static final Duration RESET_TTL = Duration.ofMinutes(10);
    /** 로그인 토큰의 사용자 id (users.id). 데이터 소유 확인(내 카메라)은 이 값으로 — 요청마다 아이디로 id 를 찾지 않는다. */
    public static final String UID_CLAIM = "uid";
    /** 재설정 토큰이 발급될 때의 비밀번호 해시 지문. 비밀번호가 바뀌면 달라져 토큰이 1회용이 된다. */
    static final String PASSWORD_FINGERPRINT_CLAIM = "pwf";

    private final JwtEncoder encoder;
    private final AuthProperties props;
    private final Clock clock;
    private final NimbusJwtDecoder resetDecoder;

    @Autowired
    public TokenService(JwtEncoder encoder, SecretKey jwtSigningKey, AuthProperties props) {
        this(encoder, jwtSigningKey, props, Clock.systemUTC());
    }

    TokenService(JwtEncoder encoder, SecretKey jwtSigningKey, AuthProperties props, Clock clock) {
        this.encoder = encoder;
        this.props = props;
        this.clock = clock;
        // 재설정 토큰 검증기는 빈으로 만들지 않는다 — JwtDecoder 빈이 둘이 되면 resource server 가 어느 것을 쓸지 모호해진다
        this.resetDecoder = NimbusJwtDecoder.withSecretKey(jwtSigningKey).macAlgorithm(MacAlgorithm.HS256).build();
        this.resetDecoder.setJwtValidator(new DelegatingOAuth2TokenValidator<>(
                JwtValidators.createDefaultWithIssuer(props.issuer()),
                new JwtClaimValidator<List<String>>(JwtClaimNames.AUD,
                        aud -> aud != null && aud.contains(RESET_AUDIENCE))));
    }

    public IssuedToken issue(UserAccount user) {
        return issue(user, clock.instant());
    }

    /**
     * 발급 시각을 정해서 발급 — 비밀번호 변경 직후의 새 토큰용. 변경 시각은 다음 초 경계로 저장되므로(AuthService) 그 시각으로
     * 발급해야 무효화 검사(iat ≥ 변경 시각)를 통과한다. 최대 1초 미래의 iat 가 되며, 미래 iat 를 거부하는 검사는 두지 않는다
     * ({@link CredentialsNotChangedValidator} 참고). 만료는 그 발급 시각 + TTL.
     */
    IssuedToken issue(UserAccount user, Instant issuedAt) {
        Instant now = issuedAt;
        Instant expiredAt = now.plus(props.tokenTtl());
        JwtClaimsSet claims = JwtClaimsSet.builder()
                .issuer(props.issuer())
                .subject(user.username())
                .audience(List.of(ACCESS_AUDIENCE))
                .issuedAt(now)
                .expiresAt(expiredAt)
                .claim(SecurityConfig.ROLES_CLAIM, List.of(user.role()))
                .claim(UID_CLAIM, user.id())
                .build();
        return new IssuedToken(sign(claims), expiredAt);
    }

    /** roles 클레임이 없다 — 재설정 토큰은 어떤 권한도 주지 않는다. */
    IssuedToken issueReset(String username, String passwordFingerprint) {
        Instant now = clock.instant();
        Instant expiresAt = now.plus(RESET_TTL);
        JwtClaimsSet claims = JwtClaimsSet.builder()
                .issuer(props.issuer())
                .subject(username)
                .audience(List.of(RESET_AUDIENCE))
                .issuedAt(now)
                .expiresAt(expiresAt)
                .claim(PASSWORD_FINGERPRINT_CLAIM, passwordFingerprint)
                .build();
        return new IssuedToken(sign(claims), expiresAt);
    }

    /** 서명·만료·iss·aud(재설정) 가 맞으면 내용, 아니면 empty. 이유는 구분하지 않는다. */
    Optional<ResetClaims> verifyReset(String token) {
        if (token == null || token.isBlank()) {
            return Optional.empty();
        }
        try {
            Jwt jwt = resetDecoder.decode(token);
            String fingerprint = jwt.getClaimAsString(PASSWORD_FINGERPRINT_CLAIM);
            return fingerprint == null ? Optional.empty()
                    : Optional.of(new ResetClaims(jwt.getSubject(), fingerprint));
        } catch (JwtException e) {
            return Optional.empty();
        }
    }

    private String sign(JwtClaimsSet claims) {
        return encoder.encode(JwtEncoderParameters.from(
                JwsHeader.with(MacAlgorithm.HS256).build(), claims)).getTokenValue();
    }

    public record IssuedToken(String value, Instant expiresAt) {
    }

    record ResetClaims(String username, String passwordFingerprint) {
    }
}
