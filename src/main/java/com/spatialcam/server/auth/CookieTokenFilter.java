package com.spatialcam.server.auth;

import java.io.IOException;
import java.util.Collections;
import java.util.Enumeration;
import java.util.LinkedHashSet;
import java.util.Optional;
import java.util.Set;

import org.springframework.http.HttpHeaders;
import org.springframework.web.filter.OncePerRequestFilter;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;

/**
 * 인증 쿠키의 JWT 를 <b>CSRF 검사를 통과한 뒤에</b> 표준 {@code Authorization: Bearer} 헤더로 올려 준다.
 * 이후 인증은 resource server 의 기본 경로(헤더)가 그대로 처리한다 — 서명·iss·exp 검증 코드는 하나뿐.
 *
 * <p><b>왜 BearerTokenResolver 가 아니라 CsrfFilter 뒤의 필터인가</b>: resource server 는 자기 resolver(converter)가
 * 토큰을 찾아내는 요청을 CSRF 검사에서 <b>무조건 제외</b>한다 (OAuth2ResourceServerConfigurer#registerDefaultCsrfOverride,
 * 끌 수 있는 API 없음). resolver 가 쿠키까지 읽으면 쿠키 요청이 CSRF 면제가 돼 버린다 — 4d-1 첫 구현이 그랬고
 * DashboardSecurityTests 가 잡아냈다. 필터 순서로 해결한다:
 * <pre>
 *   CsrfFilter (원래 요청: 헤더 없음 + 쿠키 → 검사 대상) → CookieTokenFilter (쿠키 → 헤더) → BearerTokenAuthenticationFilter
 * </pre>
 *
 * <ul>
 *   <li>진짜 Authorization 헤더가 있으면 손대지 않는다 (헤더 우선, 쿠키 무시) — CSRF 판단 기준과 같다.</li>
 *   <li>로그인·로그아웃에서는 올리지 않는다: 둘 다 공개 경로인데, 무효가 된 쿠키(서버 재시작으로 키가 바뀐 경우 등)를
 *       올리면 resource server 가 401 을 내서 <b>다시 로그인하는 것조차 막힌다</b>.</li>
 * </ul>
 */
final class CookieTokenFilter extends OncePerRequestFilter {

    static final String LOGIN_PATH = "/api/auth/login";
    static final String LOGOUT_PATH = "/api/auth/logout";

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        Optional<String> token = hasAuthorizationHeader(request) || isAuthEndpoint(request)
                ? Optional.empty()
                : AuthCookies.read(request);
        chain.doFilter(token.<HttpServletRequest>map(t -> new BearerHeaderRequest(request, t)).orElse(request),
                response);
    }

    static boolean hasAuthorizationHeader(HttpServletRequest request) {
        return request.getHeader(HttpHeaders.AUTHORIZATION) != null;
    }

    static boolean isLogin(HttpServletRequest request) {
        return LOGIN_PATH.equals(path(request));
    }

    private static boolean isAuthEndpoint(HttpServletRequest request) {
        String path = path(request);
        return LOGIN_PATH.equals(path) || LOGOUT_PATH.equals(path);
    }

    /** context path 를 뺀 경로. StrictHttpFirewall 이 ';'·인코딩된 '/' 등을 먼저 거부하므로 단순 비교로 충분. */
    private static String path(HttpServletRequest request) {
        return request.getRequestURI().substring(request.getContextPath().length());
    }

    /** Authorization 헤더 하나만 덧붙인 요청 (나머지는 원래 요청 그대로). */
    private static final class BearerHeaderRequest extends HttpServletRequestWrapper {
        private final String authorization;

        BearerHeaderRequest(HttpServletRequest request, String token) {
            super(request);
            this.authorization = "Bearer " + token;
        }

        @Override
        public String getHeader(String name) {
            return HttpHeaders.AUTHORIZATION.equalsIgnoreCase(name) ? authorization : super.getHeader(name);
        }

        @Override
        public Enumeration<String> getHeaders(String name) {
            return HttpHeaders.AUTHORIZATION.equalsIgnoreCase(name)
                    ? Collections.enumeration(Set.of(authorization))
                    : super.getHeaders(name);
        }

        @Override
        public Enumeration<String> getHeaderNames() {
            Set<String> names = new LinkedHashSet<>(Collections.list(super.getHeaderNames()));
            names.add(HttpHeaders.AUTHORIZATION);
            return Collections.enumeration(names);
        }
    }
}
