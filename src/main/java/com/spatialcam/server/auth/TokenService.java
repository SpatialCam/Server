package com.spatialcam.server.auth;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Instant;
import java.util.List;

/**
 * 액세스 토큰 발급.
 *
 * <p>refresh token 을 두지 않는다: 1인 대시보드라 만료(기본 8 h) 후 다시 로그인하는 비용이 작고,
 * refresh token 은 저장·회전·폐기 목록이 필요해 "무상태" 의 이점을 깎는다. 대가: 토큰을 서버에서
 * 즉시 폐기할 수 없다(로그아웃 = 클라이언트가 토큰을 버림 / 대시보드는 서버가 쿠키를 지움). 수명을 짧게 두는 것으로 완화.
 */

@Service
public class TokenService {
    /**
     * 로그인 토큰의 aud. 검증기(JwtConfig)는 이 값이 있는 토큰만 API 에 받아 준다 — 같은 키로 서명하는 다른 용도의
     * 토큰(4d-1b-2 의 비밀번호 재설정 토큰)이 로그인 토큰으로 쓰이는 것을 막는다.
     */
    public static final String ACCESS_AUDIENCE = "spatialcam-api";

    private final JwtEncoder encoder;
    private final AuthProperties props;
    private final Clock clock;

    @Autowired
    public TokenService(JwtEncoder encoder, AuthProperties props) {
        this(encoder, props, Clock.systemUTC());
    }

    TokenService(JwtEncoder encoder, AuthProperties props, Clock clock) {
        this.encoder = encoder;
        this.props = props;
        this.clock = clock;
    }

    public IssuedToken issue(UserAccount user) {
        Instant now = clock.instant();
        Instant expiredAt = now.plus(props.tokenTtl());
        JwtClaimsSet claims = JwtClaimsSet.builder()
                .issuer(props.issuer())
                .subject(user.username())
                .audience(List.of(ACCESS_AUDIENCE))
                .issuedAt(now)
                .expiresAt(expiredAt)
                .claim(SecurityConfig.ROLES_CLAIM, List.of(user.role()))
                .build();
        String token = encoder.encode(JwtEncoderParameters.from(
                JwsHeader.with(MacAlgorithm.HS256).build(), claims)).getTokenValue();
        return new IssuedToken(token, expiredAt);
    }

    public record IssuedToken(String value, Instant expiresAt) {
    }
}
