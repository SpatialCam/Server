package com.spatialcam.server.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.client.RestClient;

import com.spatialcam.server.TestcontainersConfiguration;
import com.spatialcam.server.common.ConflictException;

/**
 * POST /api/auth/password — 로그인한 사용자의 비밀번호 변경. 실제 Tomcat + Postgres, 브라우저처럼 쿠키·CSRF 헤더를 직접 싣는다.
 *
 * <p>로그인 시도 한도는 기본값(쌍 5회)이다 — 이 클래스는 설정이 달라 자기 컨텍스트(자기 한도 카운터)를 쓴다.
 * 변경 시각이 다음 초 경계라 옛 토큰과 변경 사이에 기다릴 필요가 없다(같은 초의 옛 토큰도 끊긴다 — 시계 주입 단위 테스트).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.grpc.server.port=0",
        "spatialcam.auth.admin-password=password-change-admin",
        "spatialcam.auth.jwt-secret=dGVzdC1qd3Qtc2VjcmV0LTAxMjM0NTY3ODlhYmNkZWY="
})
@Import(TestcontainersConfiguration.class)
class PasswordChangeTests {

    static final String OLD_PASSWORD = "quiet-lake-morning";
    static final String NEW_PASSWORD = "bright-hill-evening";
    static final String XSRF_COOKIE = "XSRF-TOKEN";
    static final String XSRF_HEADER = "X-XSRF-TOKEN";

    @Value("${local.server.port}")
    int port;

    private RestClient http;
    private String username;

    @BeforeEach
    void setUp() {
        // JDK 클라이언트: 기본으로 잡히는 Apache HttpClient 5 는 429 를 받으면 Retry-After(최대 900초)만큼 기다렸다가
        // 다시 보낸다 — 잠금이 풀린 뒤의 응답을 보게 된다(AttemptLimitApiTests 와 같은 이유)
        http = RestClient.builder().requestFactory(new JdkClientHttpRequestFactory())
                .baseUrl("http://localhost:" + port)
                .defaultStatusHandler(HttpStatusCode::isError, (req, res) -> { }).build();
        username = "u" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        assertThat(http.post().uri("/api/auth/signup").contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("username", username, "password", OLD_PASSWORD, "privacyConsent", true))
                .retrieve().toBodilessEntity().getStatusCode().value()).isEqualTo(201);
    }

    @Test
    @SuppressWarnings("unchecked")
    void changeKeepsThisSessionAndEndsEveryOtherToken() {
        String browser = authCookie(login(username, OLD_PASSWORD));                       // 이 브라우저(쿠키)
        String otherDevice = (String) login(username, OLD_PASSWORD).getBody().get("access_token"); // 다른 기기(Bearer)
        // 기다리지 않는다 — 변경 시각이 다음 초 경계라 같은 초에 발급된 토큰도 끊긴다(그래서 이 테스트는 결정적이다)

        String csrf = csrfToken(browser);
        ResponseEntity<Map> res = http.post().uri("/api/auth/password")
                .header(HttpHeaders.COOKIE, browser + "; " + XSRF_COOKIE + "=" + csrf).header(XSRF_HEADER, csrf)
                .contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("currentPassword", OLD_PASSWORD, "newPassword", NEW_PASSWORD))
                .retrieve().toEntity(Map.class);

        assertThat(res.getStatusCode().value()).isEqualTo(200);
        String setCookie = setCookie(res, AuthCookies.NAME);
        assertThat(setCookie).contains("HttpOnly", "SameSite=Strict", "Path=/api", "Secure")
                .containsPattern("Max-Age=28[0-9]{3}");                                     // 로그인과 같은 속성·수명
        assertThat(res.getBody()).containsEntry("token_type", "Bearer").containsKey("expires_in");
        assertThat(value(setCookie)).isEqualTo(res.getBody().get("access_token"));         // 로그인과 같은 모양

        String renewed = AuthCookies.NAME + "=" + value(setCookie);
        assertThat(meWithCookie(renewed)).isEqualTo(200);                                   // 이 세션은 유지
        assertThat(meWithBearer((String) res.getBody().get("access_token"))).isEqualTo(200);
        assertThat(meWithCookie(browser)).isEqualTo(401);                                   // 옛 쿠키는 끝
        assertThat(meWithBearer(otherDevice)).isEqualTo(401);                               // 다른 세션도 끝

        assertThat(login(username, NEW_PASSWORD).getStatusCode().value()).isEqualTo(200);
        assertThat(login(username, OLD_PASSWORD).getStatusCode().value()).isEqualTo(401);
    }

    @Test
    void wrongCurrentPasswordIs400AndChangesNothing() {
        String token = bearer();
        ResponseEntity<Map> res = change(token, "wrong-lake-morning", NEW_PASSWORD);

        assertThat(res.getStatusCode().value()).isEqualTo(400);                            // 401 아님 — 로그인 화면으로 튕기지 않게
        assertThat(res.getBody()).containsEntry("detail", "current password is incorrect");
        assertThat(meWithBearer(token)).isEqualTo(200);                                     // 세션도 그대로
        assertThat(login(username, OLD_PASSWORD).getStatusCode().value()).isEqualTo(200);
        assertThat(login(username, NEW_PASSWORD).getStatusCode().value()).isEqualTo(401);
    }

    @Test
    void invalidInputIs400WithoutCountingAnAttempt() {
        String token = bearer();
        Map<String, String> missingNew = new java.util.HashMap<>();
        missingNew.put("currentPassword", OLD_PASSWORD);
        List<Map.Entry<Object, String>> cases = List.of(
                Map.entry(Map.of("currentPassword", "", "newPassword", NEW_PASSWORD), "current password is required"),
                Map.entry(Map.of("newPassword", NEW_PASSWORD), "current password is required"),
                Map.entry(Map.of("currentPassword", OLD_PASSWORD, "newPassword", OLD_PASSWORD),
                        "new password must be different from the current password"),
                Map.entry(missingNew, "password is required"),
                Map.entry(Map.of("currentPassword", OLD_PASSWORD, "newPassword", "too-short"),
                        "password must be 15 to 20 characters"),
                Map.entry(Map.of("currentPassword", OLD_PASSWORD, "newPassword", username + "-x1"),
                        "password must not contain the username"),
                Map.entry("[1, 2]", "request body is not valid JSON of the expected shape"),
                Map.entry("null", "request body is not valid JSON of the expected shape"));
        for (Map.Entry<Object, String> c : cases) {
            ResponseEntity<Map> res = http.post().uri("/api/auth/password")
                    .header(HttpHeaders.AUTHORIZATION, "Bearer " + token).contentType(MediaType.APPLICATION_JSON)
                    .body(c.getKey()).retrieve().toEntity(Map.class);
            assertThat(res.getStatusCode().value()).as("%s", c.getKey()).isEqualTo(400);
            assertThat(res.getBody()).as("%s", c.getKey()).containsEntry("detail", c.getValue());
        }
        // 8번(> 쌍 한도 5) 틀렸어도 시도로 세지 않았다 — 맞는 요청은 통과
        assertThat(change(token, OLD_PASSWORD, NEW_PASSWORD).getStatusCode().value()).isEqualTo(200);
    }

    @Test
    void needsAuthenticationAndCsrfForCookiesOnly() {
        Map<String, String> body = Map.of("currentPassword", OLD_PASSWORD, "newPassword", NEW_PASSWORD);
        assertThat(http.post().uri("/api/auth/password").contentType(MediaType.APPLICATION_JSON).body(body)
                .retrieve().toBodilessEntity().getStatusCode().value()).isEqualTo(401);

        String browser = authCookie(login(username, OLD_PASSWORD));
        String csrf = csrfToken(browser);
        assertThat(http.post().uri("/api/auth/password")                                   // 쿠키 + CSRF 헤더 없음
                .header(HttpHeaders.COOKIE, browser + "; " + XSRF_COOKIE + "=" + csrf)
                .contentType(MediaType.APPLICATION_JSON).body(body)
                .retrieve().toBodilessEntity().getStatusCode().value()).isEqualTo(403);
        assertThat(http.post().uri("/api/auth/password")                                   // 헤더 값 틀림
                .header(HttpHeaders.COOKIE, browser + "; " + XSRF_COOKIE + "=" + csrf).header(XSRF_HEADER, "x" + csrf)
                .contentType(MediaType.APPLICATION_JSON).body(body)
                .retrieve().toBodilessEntity().getStatusCode().value()).isEqualTo(403);
        assertThat(login(username, OLD_PASSWORD).getStatusCode().value()).isEqualTo(200);   // 안 바뀜

        assertThat(change(bearer(), OLD_PASSWORD, NEW_PASSWORD).getStatusCode().value()).isEqualTo(200); // Bearer 는 CSRF 면제
    }

    @Test
    void repeatedWrongCurrentPasswordLocksTogetherWithLogin() {
        String token = bearer();
        for (int i = 0; i < 5; i++) {                                                      // 로그인 쌍 한도 5 (기본값)
            assertThat(change(token, "wrong-lake-morning", NEW_PASSWORD).getStatusCode().value()).isEqualTo(400);
        }
        ResponseEntity<Map> locked = change(token, OLD_PASSWORD, NEW_PASSWORD);           // 맞는 비밀번호도 잠금 중엔 거절
        assertThat(locked.getStatusCode().value()).isEqualTo(429);
        assertThat(locked.getHeaders().getFirst(HttpHeaders.RETRY_AFTER)).isNotBlank();
        assertThat(locked.getBody()).containsEntry("type", "urn:spatialcam:problem:too-many-attempts")
                .containsKey("retryAfterSeconds");
        assertThat(login(username, OLD_PASSWORD).getStatusCode().value()).isEqualTo(429); // 로그인과 같은 한도
    }

    @Test
    void aConcurrentChangeThatWonFirstIs409() {
        UserStore users = mock(UserStore.class);
        PasswordEncoder encoder = mock(PasswordEncoder.class);
        TokenService tokens = mock(TokenService.class);
        AttemptLimiter attempts = mock(AttemptLimiter.class);
        ApplicationEventPublisher events = mock(ApplicationEventPublisher.class);
        when(users.findByUserName("alice")).thenReturn(Optional.of(ALICE));
        when(encoder.matches(anyString(), any())).thenReturn(true);
        when(encoder.encode(anyString())).thenReturn("hash-2");
        when(users.updatePasswordIfUnchanged(anyString(), anyString(), anyString(), any())).thenReturn(false);
        AuthService service = new AuthService(users, mock(CameraCredentials.class), encoder, tokens, attempts, events,
                Clock.systemUTC());

        assertThatThrownBy(() -> service.changePassword("alice", OLD_PASSWORD, NEW_PASSWORD, "127.0.0.1"))
                .isInstanceOf(ConflictException.class);
        verify(tokens, never()).issue(any(), any());           // 진 쪽은 토큰을 받지 않는다
        verify(tokens, never()).issue(any());
        verify(attempts, never()).succeeded(any(), any());     // 성공 처리는 저장이 된 뒤에만
        verify(events, never()).publishEvent(any(Object.class));
    }

    @Test
    void aTokenIssuedEarlierInTheSameSecondIsRevokedByTheChange() {
        // 시계 주입: 10:00:00.400 에 변경. 같은 초(10:00:00)에 먼저 발급된 토큰도 끊겨야 한다(reviewer I-1)
        Clock clock = Clock.fixed(Instant.parse("2026-12-03T10:00:00.400Z"), ZoneOffset.UTC);
        Instant sameSecond = Instant.parse("2026-12-03T10:00:00Z");
        Instant nextSecond = Instant.parse("2026-12-03T10:00:01Z");
        UserStore users = mock(UserStore.class);
        PasswordEncoder encoder = mock(PasswordEncoder.class);
        TokenService tokens = mock(TokenService.class);
        ApplicationEventPublisher events = mock(ApplicationEventPublisher.class);
        when(users.findByUserName("alice")).thenReturn(Optional.of(ALICE));
        when(encoder.matches(anyString(), any())).thenReturn(true);
        when(encoder.encode(anyString())).thenReturn("hash-2");
        when(users.updatePasswordIfUnchanged(anyString(), anyString(), anyString(), any())).thenReturn(true);
        when(tokens.issue(any(), any())).thenReturn(new TokenService.IssuedToken("new", nextSecond.plusSeconds(60)));
        AuthService service = new AuthService(users, mock(CameraCredentials.class), encoder, tokens,
                mock(AttemptLimiter.class), events, clock);

        service.changePassword("alice", OLD_PASSWORD, NEW_PASSWORD, "127.0.0.1");

        verify(users).updatePasswordIfUnchanged("alice", "hash-1", "hash-2", nextSecond);   // 다음 초 경계로 저장
        verify(tokens).issue(ALICE, nextSecond);                                             // 새 토큰 iat = 그 시각
        verify(events).publishEvent(new CredentialsChanged(1));                              // SSE 정리

        UserStore stored = mock(UserStore.class);
        when(stored.credentialsChangedAt("alice")).thenReturn(Optional.of(nextSecond));
        CredentialsNotChangedValidator validator = new CredentialsNotChangedValidator(stored);
        assertThat(validator.validate(jwt(sameSecond)).hasErrors()).isTrue();    // 같은 초의 옛 토큰 → 401
        assertThat(validator.validate(jwt(nextSecond)).hasErrors()).isFalse();   // 새 토큰은 통과
    }

    @Test
    void passwordResetUsesTheSameNextSecondRule() {
        Clock clock = Clock.fixed(Instant.parse("2026-12-03T10:00:00.999Z"), ZoneOffset.UTC);
        UserStore users = mock(UserStore.class);
        PasswordEncoder encoder = mock(PasswordEncoder.class);
        TokenService tokens = mock(TokenService.class);
        ApplicationEventPublisher events = mock(ApplicationEventPublisher.class);
        when(tokens.verifyReset("reset")).thenReturn(Optional.of(
                new TokenService.ResetClaims("alice", AuthService.fingerprint("hash-1"))));
        when(users.findByUserName("alice")).thenReturn(Optional.of(ALICE));
        when(encoder.encode(anyString())).thenReturn("hash-2");
        when(users.updatePasswordIfUnchanged(anyString(), anyString(), anyString(), any())).thenReturn(true);
        AuthService service = new AuthService(users, mock(CameraCredentials.class), encoder, tokens,
                mock(AttemptLimiter.class), events, clock);

        service.resetPassword("reset", NEW_PASSWORD);

        verify(users).updatePasswordIfUnchanged("alice", "hash-1", "hash-2", Instant.parse("2026-12-03T10:00:01Z"));
        verify(events).publishEvent(new CredentialsChanged(1));
        assertThat(AuthService.revokedFrom(Instant.parse("2026-12-03T10:00:00Z")))   // 경계 위에서도 다음 초
                .isEqualTo(Instant.parse("2026-12-03T10:00:01Z"));
    }

    // ---------------------------------------------------------------- helpers

    static final UserAccount ALICE = new UserAccount(1, "alice", "hash-1", "USER");

    private static Jwt jwt(Instant issuedAt) {
        return Jwt.withTokenValue("t").header("alg", "HS256").subject("alice").issuedAt(issuedAt)
                .expiresAt(issuedAt.plusSeconds(60)).build();
    }

    @SuppressWarnings("unchecked")
    private ResponseEntity<Map> change(String token, String current, String next) {
        return http.post().uri("/api/auth/password").header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                .contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("currentPassword", current, "newPassword", next)).retrieve().toEntity(Map.class);
    }

    private String bearer() {
        return (String) login(username, OLD_PASSWORD).getBody().get("access_token");
    }

    @SuppressWarnings("unchecked")
    private ResponseEntity<Map> login(String user, String password) {
        return http.post().uri("/api/auth/login").contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("username", user, "password", password)).retrieve().toEntity(Map.class);
    }

    private int meWithCookie(String cookie) {
        return http.get().uri("/api/auth/me").header(HttpHeaders.COOKIE, cookie)
                .retrieve().toBodilessEntity().getStatusCode().value();
    }

    private int meWithBearer(String token) {
        return http.get().uri("/api/auth/me").header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                .retrieve().toBodilessEntity().getStatusCode().value();
    }

    /** 로그인 응답 → "spatialcam_token=..." (Cookie 헤더에 넣을 형태). */
    private static String authCookie(ResponseEntity<Map> login) {
        assertThat(login.getStatusCode().value()).isEqualTo(200);
        return AuthCookies.NAME + "=" + value(setCookie(login, AuthCookies.NAME));
    }

    private String csrfToken(String authCookie) {
        ResponseEntity<Map> me = http.get().uri("/api/auth/me").header(HttpHeaders.COOKIE, authCookie)
                .retrieve().toEntity(Map.class);
        return value(setCookie(me, XSRF_COOKIE));
    }

    private static String setCookie(ResponseEntity<?> res, String name) {
        List<String> all = res.getHeaders().getOrEmpty(HttpHeaders.SET_COOKIE);
        return all.stream().filter(c -> c.startsWith(name + "=")).findFirst()
                .orElseThrow(() -> new AssertionError("no Set-Cookie " + name + " in " + all));
    }

    private static String value(String setCookie) {
        int eq = setCookie.indexOf('=');
        int semi = setCookie.indexOf(';');
        return setCookie.substring(eq + 1, semi < 0 ? setCookie.length() : semi);
    }
}
