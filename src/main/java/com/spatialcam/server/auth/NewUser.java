package com.spatialcam.server.auth;

import java.time.Instant;

/**
 * users 에 넣을 새 행.
 *
 * @param passwordHash         DelegatingPasswordEncoder 형식 ("{bcrypt}...")
 * @param role                 ADMIN | USER — 요청 값이 아니라 서버가 정한다
 * @param privacyConsentedAt   개인정보 처리 동의 시각. 가입(USER)은 필수, 초기 관리자는 null
 * @param credentialsChangedAt 비밀번호 설정 시각 (JVM 시계) — 이보다 이른 iat 의 토큰은 거부된다
 */
public record NewUser(String username, String passwordHash, String role,
                      Instant privacyConsentedAt, Instant credentialsChangedAt) {
}
