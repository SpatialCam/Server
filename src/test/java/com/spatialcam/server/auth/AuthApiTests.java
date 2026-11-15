package com.spatialcam.server.auth;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;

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
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.web.client.RestClient;

import com.spatialcam.server.TestcontainersConfiguration;

/**
 * REST 인증 통합 테스트: 실제 Tomcat(임의 포트) + 실제 Postgres. 브라우저/앱이 하는 것과 같은 HTTP 요청.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.grpc.server.port=0",
        "spatialcam.auth.admin-username=admin",
        "spatialcam.auth.admin-password=" + AuthApiTests.ADMIN_PASSWORD,
        // 32바이트 "test-jwt-secret-0123456789abcdef" 의 base64
        "spatialcam.auth.jwt-secret=dGVzdC1qd3Qtc2VjcmV0LTAxMjM0NTY3ODlhYmNkZWY="
})
@Import(TestcontainersConfiguration.class)
class AuthApiTests {

    static final String ADMIN_PASSWORD = "correct-horse-battery";

    @Value("${local.server.port}")
    int port;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    JwtEncoder jwtEncoder;

    private RestClient http;

    @BeforeEach
    void client() {
        http = RestClient.builder()
                .baseUrl("http://localhost:" + port)
                // 4xx/5xx 도 예외 대신 응답으로 받아 상태 코드를 검증한다
                .defaultStatusHandler(HttpStatusCode::isError, (req, res) -> { })
                .build();
    }

    // ---------------------------------------------------------------- 로그인

    @Test
    void correctPasswordReturnsBearerTokenThatAuthorizesApi() {
        ResponseEntity<Map> login = login("admin", ADMIN_PASSWORD);

        assertThat(login.getStatusCode().value()).isEqualTo(200);
        assertThat(login.getBody()).containsEntry("token_type", "Bearer");
        assertThat(((Number) login.getBody().get("expires_in")).longValue())
                .isBetween(Duration.ofHours(8).toSeconds() - 60, Duration.ofHours(8).toSeconds());

        ResponseEntity<Map> me = me((String) login.getBody().get("access_token"));
        assertThat(me.getStatusCode().value()).isEqualTo(200);
        assertThat(me.getBody()).containsEntry("username", "admin");
        assertThat((List<String>) me.getBody().get("roles")).containsExactly("ROLE_ADMIN");
    }

    @Test
    void wrongPasswordAndUnknownUserGetTheSameAnswer() {
        ResponseEntity<Map> wrongPassword = login("admin", "nope");
        ResponseEntity<Map> unknownUser = login("nobody", "nope");

        assertThat(wrongPassword.getStatusCode().value()).isEqualTo(401);
        assertThat(unknownUser.getStatusCode().value()).isEqualTo(401);
        // 계정 존재 여부가 응답 내용으로 새지 않는다
        assertThat(wrongPassword.getBody().get("detail")).isEqualTo(unknownUser.getBody().get("detail"));
    }

    @Test
    void blankCredentialsAre400() {
        assertThat(login("", "").getStatusCode().value()).isEqualTo(400);
    }

    @Test
    void passwordIsStoredOnlyAsBcryptHash() {
        String hash = jdbc.sql("select password_hash from users where username = 'admin'")
                .query(String.class).single();
        assertThat(hash).startsWith("{bcrypt}").doesNotContain(ADMIN_PASSWORD);
    }

    // ---------------------------------------------------------------- 보호된 API

    @Test
    void missingTokenIs401WithBearerChallenge() {
        ResponseEntity<Map> res = http.get().uri("/api/auth/me").retrieve().toEntity(Map.class);

        assertThat(res.getStatusCode().value()).isEqualTo(401);
        assertThat(res.getHeaders().getFirst(HttpHeaders.WWW_AUTHENTICATE)).startsWith("Bearer");
    }

    @Test
    void tamperedTokenIs401() {
        String token = (String) login("admin", ADMIN_PASSWORD).getBody().get("access_token");
        // payload 의 한 글자를 바꾼다 → 서명 불일치 (예: 누가 roles 를 고쳐 보려는 경우)
        String[] parts = token.split("\\.");
        char c = parts[1].charAt(5);
        parts[1] = parts[1].substring(0, 5) + (c == 'A' ? 'B' : 'A') + parts[1].substring(6);
        String tampered = String.join(".", parts);

        assertThat(me(tampered).getStatusCode().value()).isEqualTo(401);
    }

    @Test
    void expiredTokenIs401() {
        Instant past = Instant.now().minus(Duration.ofHours(1));
        String expired = sign(JwtClaimsSet.builder()
                .issuer("spatialcam-server").subject("admin")
                .issuedAt(past).expiresAt(past.plus(Duration.ofMinutes(5)))   // 55분 전 만료 (시계 오차 60 s 초과)
                .claim("roles", List.of("ADMIN")).build());

        assertThat(me(expired).getStatusCode().value()).isEqualTo(401);
    }

    @Test
    void tokenFromAnotherIssuerIs401() {
        Instant now = Instant.now();
        String foreign = sign(JwtClaimsSet.builder()
                .issuer("someone-else").subject("admin")
                .issuedAt(now).expiresAt(now.plus(Duration.ofHours(1)))
                .claim("roles", List.of("ADMIN")).build());

        assertThat(me(foreign).getStatusCode().value()).isEqualTo(401);
    }

    // ---------------------------------------------------------------- helpers

    private ResponseEntity<Map> login(String username, String password) {
        return http.post().uri("/api/auth/login")
                .contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("username", username, "password", password))
                .retrieve().toEntity(Map.class);
    }

    private ResponseEntity<Map> me(String token) {
        return http.get().uri("/api/auth/me")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                .retrieve().toEntity(Map.class);
    }

    /** 서버와 같은 키로 서명 — 만료/발급자 검증만 따로 시험하기 위해. */
    private String sign(JwtClaimsSet claims) {
        return jwtEncoder.encode(JwtEncoderParameters.from(
                JwsHeader.with(MacAlgorithm.HS256).build(), claims)).getTokenValue();
    }
}