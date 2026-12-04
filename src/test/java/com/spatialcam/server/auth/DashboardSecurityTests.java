package com.spatialcam.server.auth;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.client.RestClient;

import com.spatialcam.server.TestcontainersConfiguration;

/**
 * 웹 대시보드 경로의 보안 통합 테스트: 실제 Tomcat + Postgres, 브라우저가 보내는 것과 같은 쿠키·헤더를 직접 실어 보낸다.
 *
 * <p>검증 대상: 인증 쿠키 속성, 쿠키로 API 접근, CSRF(쿠키 요청만), 로그아웃, 보안 헤더(CSP), 정적 경로 공개.
 * 테스트 클라이언트는 쿠키를 자동 저장하지 않으므로 Set-Cookie 를 읽어 Cookie 헤더로 되돌려 보낸다.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.grpc.server.port=0",
        "spatialcam.auth.admin-password=" + DashboardSecurityTests.PASSWORD,
        "spatialcam.auth.jwt-secret=dGVzdC1qd3Qtc2VjcmV0LTAxMjM0NTY3ODlhYmNkZWY=",
        "spatialcam.s3.public-endpoint=" + DashboardSecurityTests.STORAGE
})
@Import(TestcontainersConfiguration.class)
class DashboardSecurityTests {

    static final String PASSWORD = "dashboard-test-password";            // admin (정책 미적용)
    /** 4d-1c: 데이터 API(/api/profiles)는 USER 전용 — CSRF 판정용 요청은 가입한 사용자로 보낸다. */
    static final String USER_PASSWORD = "quiet-dashboard-lake";
    static final String STORAGE = "http://192.168.0.10:9000";
    static final String XSRF_COOKIE = "XSRF-TOKEN";
    static final String XSRF_HEADER = "X-XSRF-TOKEN";
    /** 서비스 검증에서 400 이 나는 본문 — CSRF 를 통과했는지(403 이 아닌지)만 보려는 용도. DB 를 건드리지 않는다. */
    static final Map<String, Object> INVALID_PROFILE = Map.of("name", "", "unknownEventIds", List.of("x"));

    @Value("${local.server.port}")
    int port;

    private RestClient http;
    private String username;

    @BeforeEach
    void client() {
        http = RestClient.builder()
                .baseUrl("http://localhost:" + port)
                .defaultStatusHandler(HttpStatusCode::isError, (req, res) -> { })
                .build();
        username = "u" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        assertThat(http.post().uri("/api/auth/signup").contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("username", username, "password", USER_PASSWORD, "privacyConsent", true))
                .retrieve().toBodilessEntity().getStatusCode().value()).isEqualTo(201);
    }

    // ---------------------------------------------------------------- 인증 쿠키

    @Test
    void loginSetsHttpOnlyStrictCookieScopedToApi() {
        ResponseEntity<Map> login = login();

        assertThat(login.getStatusCode().value()).isEqualTo(200);
        String setCookie = setCookie(login, AuthCookies.NAME);
        assertThat(setCookie)
                .contains("HttpOnly", "SameSite=Strict", "Path=/api", "Secure")   // cookie-secure 기본값 true
                .containsPattern("Max-Age=28[0-9]{3}");                          // 8 h = 28800 s (발급 지연 허용)
        // 쿠키 값 = body 의 토큰 (같은 JWT 를 담는 그릇이 다를 뿐)
        assertThat(value(setCookie)).isEqualTo(login.getBody().get("access_token"));
    }

    @Test
    void cookieAloneAuthenticatesApi() {
        String auth = authCookie();

        ResponseEntity<Map> me = http.get().uri("/api/auth/me").header(HttpHeaders.COOKIE, auth)
                .retrieve().toEntity(Map.class);
        int profiles = http.get().uri("/api/profiles").header(HttpHeaders.COOKIE, auth)
                .retrieve().toBodilessEntity().getStatusCode().value();

        assertThat(me.getStatusCode().value()).isEqualTo(200);
        assertThat(me.getBody()).containsEntry("username", username);
        assertThat(profiles).isEqualTo(200);
    }

    @Test
    void invalidCookieIs401() {
        int status = http.get().uri("/api/auth/me").header(HttpHeaders.COOKIE, AuthCookies.NAME + "=not-a-jwt")
                .retrieve().toBodilessEntity().getStatusCode().value();
        assertThat(status).isEqualTo(401);
    }

    @Test
    void staleCookieDoesNotBlockLogin() {
        // 서버 재시작(임의 키) 등으로 무효가 된 쿠키가 남아 있어도 다시 로그인할 수 있어야 한다
        ResponseEntity<Map> login = http.post().uri("/api/auth/login")
                .header(HttpHeaders.COOKIE, AuthCookies.NAME + "=not-a-jwt")
                .contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("username", username, "password", USER_PASSWORD))
                .retrieve().toEntity(Map.class);
        assertThat(login.getStatusCode().value()).isEqualTo(200);
    }

    // ---------------------------------------------------------------- CSRF

    @Test
    void meIssuesReadableCsrfCookie() {
        ResponseEntity<Map> me = http.get().uri("/api/auth/me").header(HttpHeaders.COOKIE, authCookie())
                .retrieve().toEntity(Map.class);

        String xsrf = setCookie(me, XSRF_COOKIE);
        assertThat(value(xsrf)).isNotBlank();
        // SPA 가 읽어서 헤더로 보내야 하므로 HttpOnly 가 아니어야 한다
        assertThat(xsrf).doesNotContainIgnoringCase("HttpOnly").contains("SameSite=Strict");
    }

    @Test
    void cookieAuthenticatedPostWithoutCsrfTokenIs403() {
        int status = postProfile(authCookie(), null).getStatusCode().value();
        assertThat(status).isEqualTo(403);
    }

    @Test
    void cookieAuthenticatedPostWithWrongCsrfTokenIs403() {
        String auth = authCookie();
        String token = csrfToken(auth);

        int status = postProfile(auth + "; " + XSRF_COOKIE + "=" + token, "wrong-" + token)
                .getStatusCode().value();
        assertThat(status).isEqualTo(403);
    }

    @Test
    void cookieAuthenticatedPostWithCsrfTokenReachesController() {
        String auth = authCookie();
        String token = csrfToken(auth);

        ResponseEntity<Map> res = postProfile(auth + "; " + XSRF_COOKIE + "=" + token, token);

        // CSRF 통과 → 컨트롤러·서비스까지 가서 업무 검증(이름 비어 있음)으로 400
        assertThat(res.getStatusCode().value()).isEqualTo(400);
        assertThat(res.getBody().get("detail")).isEqualTo("name is required");
    }

    @Test
    void bearerPostDoesNotNeedCsrfToken() {
        String token = (String) login().getBody().get("access_token");

        ResponseEntity<Map> res = http.post().uri("/api/profiles")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                .contentType(MediaType.APPLICATION_JSON)
                .body(INVALID_PROFILE)
                .retrieve().toEntity(Map.class);

        assertThat(res.getStatusCode().value()).isEqualTo(400);
    }

    @Test
    void loginDoesNotNeedCsrfToken() {
        // 최초 로그인 때는 CSRF 토큰이 아직 없다 (me 는 로그인 후에야 200)
        assertThat(login().getStatusCode().value()).isEqualTo(200);
    }

    // ---------------------------------------------------------------- 로그아웃

    @Test
    void logoutClearsCookie() {
        String auth = authCookie();
        String token = csrfToken(auth);

        ResponseEntity<Void> res = http.post().uri("/api/auth/logout")
                .header(HttpHeaders.COOKIE, auth + "; " + XSRF_COOKIE + "=" + token)
                .header(XSRF_HEADER, token)
                .retrieve().toBodilessEntity();

        assertThat(res.getStatusCode().value()).isEqualTo(204);
        String cleared = setCookie(res, AuthCookies.NAME);
        assertThat(value(cleared)).isEmpty();
        assertThat(cleared).contains("Max-Age=0", "Path=/api", "HttpOnly", "SameSite=Strict");
    }

    @Test
    void cookieLogoutWithoutCsrfTokenIs403() {
        int status = http.post().uri("/api/auth/logout").header(HttpHeaders.COOKIE, authCookie())
                .retrieve().toBodilessEntity().getStatusCode().value();
        assertThat(status).isEqualTo(403);
    }

    // ---------------------------------------------------------------- 보안 헤더 · 정적 경로

    @Test
    void securityHeadersOnStaticAndApiResponses() {
        for (String path : List.of("/", "/api/auth/me")) {
            HttpHeaders headers = http.get().uri(path).retrieve().toBodilessEntity().getHeaders();

            assertThat(headers.getFirst("Content-Security-Policy"))
                    .as(path)
                    .contains("default-src 'self'", "script-src 'self'", "style-src 'self'",
                            "img-src 'self' " + STORAGE, "media-src 'self' blob: " + STORAGE,
                            "connect-src 'self'", "object-src 'none'", "frame-ancestors 'none'");
            assertThat(headers.getFirst("X-Content-Type-Options")).as(path).isEqualTo("nosniff");
            assertThat(headers.getFirst("X-Frame-Options")).as(path).isEqualTo("DENY");
            assertThat(headers.getFirst("Referrer-Policy")).as(path).isEqualTo("no-referrer");
            assertThat(headers.getFirst("Permissions-Policy")).as(path)
                    .isEqualTo("camera=(), microphone=(), geolocation=()");
        }
    }

    @Test
    void staticPathsArePublic() {
        // dist 가 빌드에 포함됐으면 200, 아니면 404 — 어느 쪽이든 인증을 요구하지 않는다
        for (String path : List.of("/", "/index.html", "/assets/app.js")) {
            int status = http.get().uri(path).retrieve().toBodilessEntity().getStatusCode().value();
            assertThat(status).as(path).isNotIn(401, 403);
        }
    }

    // ---------------------------------------------------------------- helpers

    private ResponseEntity<Map> login() {
        return http.post().uri("/api/auth/login")
                .contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("username", username, "password", USER_PASSWORD))
                .retrieve().toEntity(Map.class);
    }

    /** 로그인 → "spatialcam_token=..." (Cookie 헤더에 넣을 형태). */
    private String authCookie() {
        return AuthCookies.NAME + "=" + value(setCookie(login(), AuthCookies.NAME));
    }

    /** me 호출로 발급된 CSRF 토큰 값. */
    private String csrfToken(String authCookie) {
        ResponseEntity<Map> me = http.get().uri("/api/auth/me").header(HttpHeaders.COOKIE, authCookie)
                .retrieve().toEntity(Map.class);
        return value(setCookie(me, XSRF_COOKIE));
    }

    private ResponseEntity<Map> postProfile(String cookies, String csrfHeader) {
        RestClient.RequestBodySpec req = http.post().uri("/api/profiles")
                .header(HttpHeaders.COOKIE, cookies)
                .contentType(MediaType.APPLICATION_JSON);
        if (csrfHeader != null) {
            req = req.header(XSRF_HEADER, csrfHeader);
        }
        return req.body(INVALID_PROFILE).retrieve().toEntity(Map.class);
    }

    private static String setCookie(ResponseEntity<?> res, String name) {
        List<String> all = res.getHeaders().getOrEmpty(HttpHeaders.SET_COOKIE);
        return all.stream().filter(c -> c.startsWith(name + "=")).findFirst()
                .orElseThrow(() -> new AssertionError("no Set-Cookie " + name + " in " + all));
    }

    /** "name=value; Path=..." → value */
    private static String value(String setCookie) {
        int eq = setCookie.indexOf('=');
        int semi = setCookie.indexOf(';');
        return setCookie.substring(eq + 1, semi < 0 ? setCookie.length() : semi);
    }
}
