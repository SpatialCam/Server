package com.spatialcam.server.auth;

import java.time.Instant;

import org.springframework.security.core.Authentication;
import org.springframework.security.oauth2.jwt.Jwt;

/**
 * 컨트롤러가 "누가 요청했나" 를 꺼내는 곳 — 토큰 형식(JWT 클레임 이름)을 컨트롤러마다 알 필요가 없게 한 군데로.
 * 서비스에는 이 id 만 넘긴다 (서비스는 Spring Security 를 모른다).
 */
public final class CurrentUser {

    private CurrentUser() {
    }

    /**
     * 로그인 토큰의 users.id. JwtConfig 가 uid 없는 토큰을 이미 거부하므로 여기서는 항상 있다 —
     * 없으면 설정 오류라 IllegalStateException(→ 500)으로 드러나게 한다.
     */
    public static long id(Authentication authentication) {
        if (authentication != null && authentication.getPrincipal() instanceof Jwt jwt
                && jwt.getClaim(TokenService.UID_CLAIM) instanceof Number uid) {
            return uid.longValue();
        }
        throw new IllegalStateException("authenticated principal has no " + TokenService.UID_CLAIM + " claim");
    }

    /** 로그인 토큰의 만료 시각 — 오래 열려 있는 연결(SSE)이 토큰보다 오래 살지 않게 할 때 쓴다. */
    public static Instant tokenExpiresAt(Authentication authentication) {
        if (authentication != null && authentication.getPrincipal() instanceof Jwt jwt && jwt.getExpiresAt() != null) {
            return jwt.getExpiresAt();
        }
        throw new IllegalStateException("authenticated principal has no expiry");
    }
}
