package com.spatialcam.server.auth;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.client.RestClient;

import com.spatialcam.server.TestcontainersConfiguration;

/**
 * 공개 가입 통합 테스트: 실제 Tomcat + Postgres. 비밀번호 규칙의 세부 경계는 {@link PasswordPolicyTests} 가 맡고,
 * 여기서는 HTTP 계약(상태 코드)·역할 고정·동의 기록·대소문자 구분·공개 경로 동작을 본다.
 * 테스트마다 고유 아이디를 써서 DB 정리 없이 독립적으로 돈다.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.grpc.server.port=0",
        "spatialcam.auth.jwt-secret=dGVzdC1qd3Qtc2VjcmV0LTAxMjM0NTY3ODlhYmNkZWY="
})
@Import(TestcontainersConfiguration.class)
class SignupTests {

    static final String PASSWORD = "quiet-lake-morning";   // 18자, 정책 통과

    @Value("${local.server.port}")
    int port;

    @Autowired
    JdbcClient jdbc;

    private RestClient http;

    @BeforeEach
    void client() {
        http = RestClient.builder()
                .baseUrl("http://localhost:" + port)
                .defaultStatusHandler(HttpStatusCode::isError, (req, res) -> { })
                .build();
    }

    @Test
    void signupThenLoginGivesUserRole() {
        String name = uniqueName();

        ResponseEntity<Map> signup = signup(name, PASSWORD, true);
        assertThat(signup.getStatusCode().value()).isEqualTo(201);
        assertThat(signup.getBody()).containsEntry("username", name);
        // 가입은 토큰·쿠키를 주지 않는다 (쿠키 발급 경로는 로그인 하나)
        assertThat(signup.getHeaders().getOrEmpty(HttpHeaders.SET_COOKIE))
            .noneMatch(c -> c.startsWith(AuthCookies.NAME + "="));

        String token = loginToken(name, PASSWORD);
        assertThat(roles(token)).containsExactly("ROLE_USER");
    }

    @Test
    void roleInRequestIsIgnored() {
        String name = uniqueName();
        Map<String, Object> body = body(name, PASSWORD, true);
        body.put("role", "ADMIN");   // mass assignment 시도

        assertThat(post(body).getStatusCode().value()).isEqualTo(201);
        assertThat(roles(loginToken(name, PASSWORD))).containsExactly("ROLE_USER");
    }

    @Test
    void duplicateUsernameIs409() {
        String name = uniqueName();
        assertThat(signup(name, PASSWORD, true).getStatusCode().value()).isEqualTo(201);

        ResponseEntity<Map> again = signup(name, "another-quiet-lake", true);
        assertThat(again.getStatusCode().value()).isEqualTo(409);
        // 먼저 가입한 사람의 비밀번호가 바뀌지 않았다
        assertThat(loginToken(name, PASSWORD)).isNotNull();
    }

    @Test
    void usernamesAreCaseSensitive() {
        String lower = uniqueName();
        String upper = lower.toUpperCase();

        assertThat(signup(lower, PASSWORD, true).getStatusCode().value()).isEqualTo(201);
        assertThat(signup(upper, PASSWORD, true).getStatusCode().value()).isEqualTo(201);
    }

    @Test
    void privacyConsentIsRequiredAndRecorded() {
        String refused = uniqueName();
        assertThat(signup(refused, PASSWORD, false).getStatusCode().value()).isEqualTo(400);

        Map<String, Object> missing = body(uniqueName(), PASSWORD, true);
        missing.remove("privacyConsent");
        assertThat(post(missing).getStatusCode().value()).isEqualTo(400);

        String agreed = uniqueName();
        assertThat(signup(agreed, PASSWORD, true).getStatusCode().value()).isEqualTo(201);
        assertThat(jdbc.sql("select privacy_consented_at is not null from users where username = :u")
                .param("u", agreed).query(Boolean.class).single()).isTrue();
    }

    @Test
    void invalidUsernameIs400() {
        for (String bad : List.of("ab", "has space", "한글아이디", "x".repeat(33))) {
            assertThat(signup(bad, PASSWORD, true).getStatusCode().value()).as(bad).isEqualTo(400);
        }
    }

    @Test
    void passwordPolicyIsEnforced() {
        String name = uniqueName();
        assertThat(signup(name, "short-pass", true).getStatusCode().value()).isEqualTo(400);           // 10자
        assertThat(signup(name, "far-too-long-password-x", true).getStatusCode().value()).isEqualTo(400); // 23자
        assertThat(signup(name, "my" + name + "!", true).getStatusCode().value()).isEqualTo(400);      // 16자, 아이디 포함
        // 실패한 시도들이 행을 남기지 않아 같은 아이디로 정상 가입 가능
        assertThat(signup(name, PASSWORD, true).getStatusCode().value()).isEqualTo(201);
    }

    @Test
    void passwordIsStoredOnlyAsBcryptHash() {
        String name = uniqueName();
        signup(name, PASSWORD, true);

        String hash = jdbc.sql("select password_hash from users where username = :u").param("u", name)
                .query(String.class).single();
        assertThat(hash).startsWith("{bcrypt}").doesNotContain(PASSWORD);
    }

    @Test
    void staleCookieDoesNotBlockSignup() {
        // 무효 쿠키가 남은 브라우저: 쿠키를 읽지도(401) CSRF 를 요구하지도(403) 않아야 한다
        ResponseEntity<Map> res = http.post().uri("/api/auth/signup")
                .header(HttpHeaders.COOKIE, AuthCookies.NAME + "=not-a-jwt")
                .contentType(MediaType.APPLICATION_JSON)
                .body(body(uniqueName(), PASSWORD, true))
                .retrieve().toEntity(Map.class);

        assertThat(res.getStatusCode().value()).isEqualTo(201);
    }

    // ---------------------------------------------------------------- helpers

    private static String uniqueName() {
        return "u" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    }

    private static Map<String, Object> body(String username, String password, boolean consent) {
        Map<String, Object> body = new HashMap<>();
        body.put("username", username);
        body.put("password", password);
        body.put("privacyConsent", consent);
        return body;
    }

    private ResponseEntity<Map> signup(String username, String password, boolean consent) {
        return post(body(username, password, consent));
    }

    private ResponseEntity<Map> post(Map<String, Object> body) {
        return http.post().uri("/api/auth/signup")
                .contentType(MediaType.APPLICATION_JSON)
                .body(body)
                .retrieve().toEntity(Map.class);
    }

    private String loginToken(String username, String password) {
        ResponseEntity<Map> login = http.post().uri("/api/auth/login")
                .contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("username", username, "password", password))
                .retrieve().toEntity(Map.class);
        assertThat(login.getStatusCode().value()).as("login " + username).isEqualTo(200);
        return (String) login.getBody().get("access_token");
    }

    @SuppressWarnings("unchecked")
    private List<String> roles(String token) {
        ResponseEntity<Map> me = http.get().uri("/api/auth/me")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                .retrieve().toEntity(Map.class);
        assertThat(me.getStatusCode().value()).isEqualTo(200);
        return (List<String>) me.getBody().get("roles");
    }
}
