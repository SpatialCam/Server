package com.spatialcam.server.auth;

import java.util.Set;

import jakarta.servlet.http.HttpServletRequest;

/**
 * 인증 관련 공개 경로와, 경로별로 "쿠키를 읽는가 / CSRF 를 요구하는가" 를 한 곳에서 정한다.
 * SecurityConfig(permitAll·CSRF)와 CookieTokenFilter(쿠키 승격)가 같은 표를 본다 — 두 곳에 따로 적으면 어긋난다.
 *
 * <table>
 *   <tr><th>경로</th><th>인증</th><th>쿠키 읽기</th><th>CSRF</th></tr>
 *   <tr><td>login, signup, recovery, password-reset</td><td>공개</td><td>안 읽음</td><td>면제</td></tr>
 *   <tr><td>logout</td><td>공개</td><td>안 읽음</td><td>쿠키가 실렸으면 필요</td></tr>
 *   <tr><td>password (변경)</td><td>인증 필수</td><td>읽음</td><td>쿠키면 필요(일반 /api 규칙 — 이 표의 집합에 넣지 않는다)</td></tr>
 * </table>
 *
 * <ul>
 *   <li>쿠키를 안 읽는 이유: 공개 경로에서 무효가 된 쿠키(서버 재시작으로 키가 바뀐 경우 등)를 읽으면 resource server 가
 *       401 을 내서 다시 로그인·가입하는 것조차 막힌다.</li>
 *   <li>CSRF 면제(login, signup, recovery, password-reset): 인증 쿠키를 자격 증명으로 쓰지 않는 요청이고
 *       (recovery 는 기기 비밀번호, password-reset 은 본문의 재설정 토큰이 증거), 다른 사이트의 form 은 JSON 본문을 보낼 수 없다
 *       (fetch 는 CORS preflight 에서 막힘). 최초 요청에는 CSRF 토큰도 아직 없다.</li>
 *   <li>logout 은 면제하지 않는다: 쿠키가 실린 요청이면 같은 출처 증명을 요구한다.</li>
 * </ul>
 */
final class AuthPaths {

    static final String LOGIN = "/api/auth/login";
    static final String SIGNUP = "/api/auth/signup";
    static final String LOGOUT = "/api/auth/logout";
    static final String RECOVERY = "/api/auth/recovery";
    static final String PASSWORD_RESET = "/api/auth/password-reset";

    /** 인증 없이 호출 가능 (POST). */
    static final Set<String> PUBLIC = Set.of(LOGIN, SIGNUP, LOGOUT, RECOVERY, PASSWORD_RESET);

    /** 인증 쿠키를 Bearer 로 승격하지 않는 경로. */
    static final Set<String> NO_COOKIE_AUTH = PUBLIC;

    /** 쿠키가 실려 있어도 CSRF 를 요구하지 않는 경로. */
    static final Set<String> CSRF_EXEMPT = Set.of(LOGIN, SIGNUP, RECOVERY, PASSWORD_RESET);

    private AuthPaths() {
    }

    static String[] publicPaths() {
        return PUBLIC.toArray(String[]::new);
    }

    static boolean readsNoCookie(HttpServletRequest request) {
        return NO_COOKIE_AUTH.contains(path(request));
    }

    static boolean csrfExempt(HttpServletRequest request) {
        return CSRF_EXEMPT.contains(path(request));
    }

    /** context path 를 뺀 경로. StrictHttpFirewall 이 ';'·인코딩된 '/' 등을 먼저 거부하므로 단순 비교로 충분. */
    private static String path(HttpServletRequest request) {
        return request.getRequestURI().substring(request.getContextPath().length());
    }
}
