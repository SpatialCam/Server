package com.spatialcam.server.auth;

import java.time.Duration;
import java.util.Optional;

import org.springframework.http.ResponseCookie;
import org.springframework.stereotype.Component;
import org.springframework.web.util.WebUtils;

import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;

/**
 * 웹 대시보드용 인증 쿠키 — 로그인 때 받은 JWT 를 그대로 담는다.
 *
 * <p>왜 쿠키인가: 브라우저 {@code EventSource}(SSE)는 Authorization 헤더를 붙일 수 없다. HttpOnly 쿠키는
 * EventSource 가 자동으로 보내고, JS 가 읽을 수 없어 XSS 가 생겨도 토큰을 훔쳐 갈 수 없다.
 *
 * <ul>
 *   <li>{@code HttpOnly}: JS(document.cookie)로 읽기 불가</li>
 *   <li>{@code SameSite=Strict}: 다른 사이트에서 시작된 요청에는 실리지 않음 → CSRF 1차 방어 (2차는 CSRF 토큰)</li>
 *   <li>{@code Path=/api}: API 요청에만 실림. 정적 파일(/, /assets/**) 요청에는 안 실려서, 서버 재시작 등으로
 *       무효가 된 쿠키가 화면 로딩까지 401 로 막는 일이 없다</li>
 *   <li>{@code Max-Age} = 토큰 남은 수명: 토큰과 쿠키가 같이 만료된다</li>
 *   <li>{@code Secure}: 설정값 ({@link AuthProperties#cookieSecure()})</li>
 * </ul>
 */
@Component
public class AuthCookies {

    public static final String NAME = "spatialcam_token";
    static final String PATH = "/api";

    private final boolean secure;

    public AuthCookies(AuthProperties props) {
        this.secure = props.cookieSecure();
    }

    /** 로그인 응답의 Set-Cookie. */
    public ResponseCookie issue(String token, Duration maxAge) {
        return base(token).maxAge(maxAge).build();
    }

    /** 로그아웃 응답의 Set-Cookie: 같은 이름·경로·속성 + Max-Age=0 → 브라우저가 즉시 지운다. */
    public ResponseCookie clear() {
        return base("").maxAge(Duration.ZERO).build();
    }

    private ResponseCookie.ResponseCookieBuilder base(String value) {
        return ResponseCookie.from(NAME, value)
                .httpOnly(true)
                .secure(secure)
                .sameSite("Strict")
                .path(PATH);
    }

    /** 요청에 실린 인증 쿠키 값 (없거나 빈 값이면 empty). */
    public static Optional<String> read(HttpServletRequest request) {
        Cookie cookie = WebUtils.getCookie(request, NAME);
        return cookie == null || cookie.getValue() == null || cookie.getValue().isBlank()
                ? Optional.empty()
                : Optional.of(cookie.getValue());
    }
}
