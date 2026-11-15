package com.spatialcam.server.auth;

/**
 * users 테이블 1행.
 *
 * @param passwordHash DelegatingPasswordEncoder 형식 ("{bcrypt}...") — 평문은 어디에도 저장하지 않는다
 * @param role         ADMIN | USER
 */
public record UserAccount(long id, String username, String passwordHash, String role) {
}
