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
 * 비밀번호 찾기·재설정 통합 테스트: 실제 Tomcat + Postgres.
 * 준비: 운영자가 카메라 출고 → 사용자 가입·로그인 → claim. 그다음 "비밀번호를 잊은" 상황을 재현한다.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.grpc.server.port=0",
        "spatialcam.auth.admin-password=" + RecoveryTests.ADMIN_PASSWORD,
        "spatialcam.auth.jwt-secret=dGVzdC1qd3Qtc2VjcmV0LTAxMjM0NTY3ODlhYmNkZWY="
})
@Import(TestcontainersConfiguration.class)
class RecoveryTests {

    static final String ADMIN_PASSWORD = "recovery-test-admin";
    static final String OLD_PASSWORD = "quiet-lake-morning";
    static final String NEW_PASSWORD = "bright-hill-evening";
    static final String RECOVERY_FAILED = "invalid camera id or device secret";

    @Value("${local.server.port}")
    int port;

    private RestClient http;

    /** 준비된 상황: 사용자 username 이 camera 를 소유, 기기 비밀번호 secret, 로그인 토큰 accessToken. */
    private String username;
    private String camera;
    private String secret;
    private String accessToken;

    @BeforeEach
    void setUp() {
        http = RestClient.builder()
                .baseUrl("http://localhost:" + port)
                .defaultStatusHandler(HttpStatusCode::isError, (req, res) -> { })
                .build();
        String admin = login("admin", ADMIN_PASSWORD).getBody().get("access_token").toString();
        camera = "cam-" + UUID.randomUUID();
        secret = post("/api/admin/cameras", admin, Map.of("cameraId", camera)).getBody().get("deviceSecret").toString();

        username = "u" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        assertThat(post("/api/auth/signup", null,
                Map.of("username", username, "password", OLD_PASSWORD, "privacyConsent", true))
                .getStatusCode().value()).isEqualTo(201);
        accessToken = login(username, OLD_PASSWORD).getBody().get("access_token").toString();
        assertThat(post("/api/cameras", accessToken, Map.of("cameraId", camera, "deviceSecret", secret))
                .getStatusCode().value()).isEqualTo(201);
    }

    @Test
    void recoverThenResetChangesPasswordAndEndsOldLogins() throws InterruptedException {
        ResponseEntity<Map> recovery = recover(camera, secret);
        assertThat(recovery.getStatusCode().value()).isEqualTo(200);
        assertThat(recovery.getBody()).containsEntry("username", username);   // 아이디도 잊은 경우
        assertThat(((Number) recovery.getBody().get("expiresIn")).longValue()).isEqualTo(600);
        String resetToken = recovery.getBody().get("resetToken").toString();

        // 토큰 iat 와 변경 시각은 초 단위로 비교된다(같은 초 안의 토큰은 살아남는 1 초 창) — 그 창을 벗어나게 기다린다
        Thread.sleep(1_100);
        ResponseEntity<Map> reset = reset(resetToken, NEW_PASSWORD);
        assertThat(reset.getStatusCode().value()).isEqualTo(204);
        assertThat(reset.getHeaders().getOrEmpty(HttpHeaders.SET_COOKIE))
                .noneMatch(c -> c.startsWith(AuthCookies.NAME + "="));   // 쿠키는 로그인에서만

        assertThat(login(username, OLD_PASSWORD).getStatusCode().value()).isEqualTo(401);
        assertThat(login(username, NEW_PASSWORD).getStatusCode().value()).isEqualTo(200);
        // 재설정 전에 발급된 로그인 토큰은 무효 (계정을 빼앗겼다 되찾는 경우 공격자의 로그인이 끊긴다)
        assertThat(me(accessToken).getStatusCode().value()).isEqualTo(401);
    }

    @Test
    void resetTokenIsSingleUse() {
        String resetToken = recover(camera, secret).getBody().get("resetToken").toString();

        assertThat(reset(resetToken, NEW_PASSWORD).getStatusCode().value()).isEqualTo(204);
        ResponseEntity<Map> again = reset(resetToken, "another-fresh-phrase");
        assertThat(again.getStatusCode().value()).isEqualTo(400);
        assertThat(login(username, NEW_PASSWORD).getStatusCode().value()).isEqualTo(200);   // 두 번째는 반영 안 됨
    }

    @Test
    void policyViolationKeepsTokenUsable() {
        String resetToken = recover(camera, secret).getBody().get("resetToken").toString();

        assertThat(reset(resetToken, "too-short").getStatusCode().value()).isEqualTo(400);
        assertThat(reset(resetToken, username + "-pass!!").getStatusCode().value()).isEqualTo(400);   // 아이디 포함
        // 비밀번호가 안 바뀌었으니 같은 토큰으로 다시 시도 가능
        assertThat(reset(resetToken, NEW_PASSWORD).getStatusCode().value()).isEqualTo(204);
    }

    @Test
    void recoveryFailuresAreIndistinguishable() {
        String admin = login("admin", ADMIN_PASSWORD).getBody().get("access_token").toString();
        String unclaimed = "cam-" + UUID.randomUUID();
        String unclaimedSecret = post("/api/admin/cameras", admin, Map.of("cameraId", unclaimed))
                .getBody().get("deviceSecret").toString();

        List<ResponseEntity<Map>> failures = List.of(
                recover(camera, "wrong-secret-value"),              // 틀린 기기 비밀번호
                recover("cam-" + UUID.randomUUID(), secret),        // 없는 카메라
                recover(unclaimed, unclaimedSecret));               // 주인 없는 카메라 (비밀번호는 맞음)
        for (ResponseEntity<Map> res : failures) {
            assertThat(res.getStatusCode().value()).isEqualTo(400);
            assertThat(res.getBody().get("detail")).isEqualTo(RECOVERY_FAILED);
            assertThat(res.getBody()).doesNotContainKey("resetToken");
        }
    }

    @Test
    void tokenPurposesDoNotMix() {
        String resetToken = recover(camera, secret).getBody().get("resetToken").toString();

        // 재설정 토큰으로 API 를 부를 수 없다 (aud 가 다름)
        assertThat(me(resetToken).getStatusCode().value()).isEqualTo(401);
        // 로그인 토큰으로 비밀번호를 바꿀 수 없다
        assertThat(reset(accessToken, NEW_PASSWORD).getStatusCode().value()).isEqualTo(400);
        // 위조 토큰
        assertThat(reset("not.a.jwt", NEW_PASSWORD).getStatusCode().value()).isEqualTo(400);
        // 위 실패들은 비밀번호를 바꾸지 않았다
        assertThat(login(username, OLD_PASSWORD).getStatusCode().value()).isEqualTo(200);
    }

    @Test
    void staleCookieDoesNotBlockRecoveryOrReset() {
        String cookie = AuthCookies.NAME + "=not-a-jwt";
        ResponseEntity<Map> recovery = http.post().uri("/api/auth/recovery")
                .header(HttpHeaders.COOKIE, cookie).contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("cameraId", camera, "deviceSecret", secret)).retrieve().toEntity(Map.class);
        assertThat(recovery.getStatusCode().value()).isEqualTo(200);

        ResponseEntity<Map> reset = http.post().uri("/api/auth/password-reset")
                .header(HttpHeaders.COOKIE, cookie).contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("resetToken", recovery.getBody().get("resetToken"), "newPassword", NEW_PASSWORD))
                .retrieve().toEntity(Map.class);
        assertThat(reset.getStatusCode().value()).isEqualTo(204);
    }

    // ---------------------------------------------------------------- helpers

    private ResponseEntity<Map> login(String user, String password) {
        return post("/api/auth/login", null, Map.of("username", user, "password", password));
    }

    private ResponseEntity<Map> recover(String cameraId, String deviceSecret) {
        return post("/api/auth/recovery", null, Map.of("cameraId", cameraId, "deviceSecret", deviceSecret));
    }

    private ResponseEntity<Map> reset(String resetToken, String newPassword) {
        return post("/api/auth/password-reset", null, Map.of("resetToken", resetToken, "newPassword", newPassword));
    }

    private ResponseEntity<Map> me(String token) {
        return http.get().uri("/api/auth/me").header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                .retrieve().toEntity(Map.class);
    }

    private ResponseEntity<Map> post(String uri, String bearer, Map<String, ?> body) {
        RestClient.RequestBodySpec req = http.post().uri(uri).contentType(MediaType.APPLICATION_JSON);
        if (bearer != null) {
            req = req.header(HttpHeaders.AUTHORIZATION, "Bearer " + bearer);
        }
        return req.body(body).retrieve().toEntity(Map.class);
    }
}
