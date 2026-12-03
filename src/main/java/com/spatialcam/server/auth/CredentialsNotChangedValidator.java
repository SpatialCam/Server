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
 * <p>정밀도: JWT 의 iat 는 초 단위(NumericDate)다. 비밀번호 변경·재설정은 변경 시각을 <b>다음 초 경계</b>(S+1, 올림)로
 * 저장하고(AuthService.revokedFrom), 변경 요청에 주는 새 토큰은 그 시각을 iat 로 발급한다. 그래서 변경한 그 초(S)에 먼저
 * 발급된 옛 토큰도 거부된다 — 예전 규칙(변경 시각을 내림해 비교)은 그 토큰을 TTL(8 h) 동안 살려 두었고, 비밀번호를 아는
 * 공격자가 초마다 로그인하면 주인이 비밀번호를 바꿔도 로그인이 남았다(reviewer I-1, 12-03).
 * <ul>
 *   <li>대가: 변경한 그 초의 나머지(최대 1 초) 안에 <b>다른 곳에서 새로 로그인한 토큰</b>도 iat = S 라 거부된다(401 → 다시 로그인).</li>
 *   <li>새 토큰의 iat 는 최대 1 초 미래다. 미래 iat 를 거부하는 검사는 없다 — JwtValidators 기본 묶음은 typ·iss·exp/nbf·x5t 만 보고,
 *       JwtIssuedAtValidator 는 쓰지 않는다(JwtConfig). 나중에 그 검사를 넣으면 허용 오차를 1 초 이상으로 둘 것.</li>
 *   <li>가입·초기 관리자 행의 변경 시각은 그대로(밀리초 포함) 저장된다 — 그래서 비교는 여전히 초로 내린 값과 한다(경계 값이면 같은 값).</li>
 * </ul>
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
