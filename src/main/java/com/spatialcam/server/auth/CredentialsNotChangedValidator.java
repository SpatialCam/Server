package com.spatialcam.server.auth;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Optional;

import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.OAuth2ErrorCodes;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2TokenValidatorResult;
import org.springframework.security.oauth2.jwt.Jwt;

/**
 * 비밀번호가 바뀐 뒤에는 그 전에 발급된 토큰을 거부한다 (재설정하면 기존 로그인이 끊긴다).
 *
 * <p>왜: JWT 는 서버에서 하나씩 폐기할 수 없다. 계정을 빼앗긴 사람이 비밀번호를 되찾아도, 공격자가 가진 토큰은
 * TTL(8 h) 동안 살아 있다. 사용자별 "자격 증명 변경 시각" 하나와 토큰의 iat 를 비교하면 토큰 목록 없이도
 * 그 시각 이전 토큰을 한꺼번에 무효로 만들 수 있다.
 *
 * <p>비용: 요청마다 users 조회 1회 (username unique 인덱스). 그래서 "완전 무상태" 가 아니라
 * "토큰은 자체 완결, 폐기 확인만 DB 조회" 다 — 보고서 표현도 그렇게. 서명 검증이 끝난 토큰에만 실행되므로
 * (NimbusJwtDecoder 는 서명 → 클레임 검증 순) 위조 토큰으로 DB 를 두드릴 수는 없다.
 *
 * <p>정밀도: JWT 의 iat 는 초 단위(NumericDate)라 변경 시각도 초로 내려 비교한다. 안 그러면 변경 직후 같은 초에
 * 발급된 새 토큰이 "변경 전" 으로 판정된다. 대가: 변경과 같은 초에 그보다 먼저 발급된 토큰은 살아남는다 (최대 1 초 창).
 */
final class CredentialsNotChangedValidator implements OAuth2TokenValidator<Jwt> {

    private static final OAuth2Error REVOKED = new OAuth2Error(OAuth2ErrorCodes.INVALID_TOKEN,
            "token was issued before the credentials changed", null);

    private final UserStore users;

    CredentialsNotChangedValidator(UserStore users) {
        this.users = users;
    }

    @Override
    public OAuth2TokenValidatorResult validate(Jwt jwt) {
        Instant issuedAt = jwt.getIssuedAt();
        Optional<Instant> changedAt = users.credentialsChangedAt(jwt.getSubject());
        if (issuedAt == null || changedAt.isEmpty()
                || issuedAt.isBefore(changedAt.get().truncatedTo(ChronoUnit.SECONDS))) {
            return OAuth2TokenValidatorResult.failure(REVOKED);   // 사용자 없음도 같은 결과
        }
        return OAuth2TokenValidatorResult.success();
    }
}
