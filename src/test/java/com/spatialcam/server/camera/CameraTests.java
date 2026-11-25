package com.spatialcam.server.camera;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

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
 * 카메라 출고·claim·목록 통합 테스트: 실제 Tomcat + Postgres. 테스트마다 고유 camera_id·아이디를 써서 독립적으로 돈다.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.grpc.server.port=0",
        "spatialcam.auth.admin-password=" + CameraTests.ADMIN_PASSWORD,
        "spatialcam.auth.jwt-secret=dGVzdC1qd3Qtc2VjcmV0LTAxMjM0NTY3ODlhYmNkZWY="
})
@Import(TestcontainersConfiguration.class)
class CameraTests {

    static final String ADMIN_PASSWORD = "camera-test-admin-pw";
    static final String PASSWORD = "quiet-lake-morning";
    static final String CLAIM_FAILED = "invalid camera id or device secret";

    @Value("${local.server.port}")
    int port;

    @Autowired
    JdbcClient jdbc;

    private RestClient http;
    private String admin;

    @BeforeEach
    void client() {
        http = RestClient.builder()
                .baseUrl("http://localhost:" + port)
                .defaultStatusHandler(HttpStatusCode::isError, (req, res) -> { })
                .build();
        admin = login("admin", ADMIN_PASSWORD);
    }

    // ---------------------------------------------------------------- 출고

    @Test
    void adminProvisionsCameraAndSeesSecretOnce() {
        String camera = uniqueCamera();
        ResponseEntity<Map> res = provision(admin, camera);

        assertThat(res.getStatusCode().value()).isEqualTo(201);
        String secret = (String) res.getBody().get("deviceSecret");
        assertThat(secret).hasSize(24);
        // 비밀번호가 담긴 응답은 캐시되면 안 된다 (Spring Security 기본 헤더)
        assertThat(res.getHeaders().getFirst(HttpHeaders.CACHE_CONTROL)).contains("no-store");
        // 서버에는 해시만
        String hash = jdbc.sql("select secret_hash from cameras where camera_id = :c").param("c", camera)
                .query(String.class).single();
        assertThat(hash).startsWith("{bcrypt}").doesNotContain(secret);
    }

    @Test
    void duplicateProvisionIs409AndKeepsOriginalSecret() {
        String camera = uniqueCamera();
        String secret = secretOf(provision(admin, camera));

        assertThat(provision(admin, camera).getStatusCode().value()).isEqualTo(409);
        // 처음 발급한 비밀번호가 여전히 유효
        assertThat(claim(newUser(), camera, secret).getStatusCode().value()).isEqualTo(201);
    }

    @Test
    void invalidCameraIdIs400() {
        for (String bad : List.of("", "has space", "x".repeat(65), "슬래시/아님")) {
            assertThat(provision(admin, bad).getStatusCode().value()).as(bad).isEqualTo(400);
        }
    }

    @Test
    void onlyAdminCanProvision() {
        assertThat(provision(newUser(), uniqueCamera()).getStatusCode().value()).isEqualTo(403);
        assertThat(provision(null, uniqueCamera()).getStatusCode().value()).isEqualTo(401);
    }

    // ---------------------------------------------------------------- claim · 목록

    @Test
    void userClaimsCameraAndSeesItInList() {
        String camera = uniqueCamera();
        String secret = secretOf(provision(admin, camera));
        String user = newUser();

        ResponseEntity<Map> claimed = claim(user, camera, secret);
        assertThat(claimed.getStatusCode().value()).isEqualTo(201);
        assertThat(claimed.getBody()).containsEntry("cameraId", camera);
        assertThat(claimed.getBody().get("claimedAt")).isNotNull();

        assertThat(cameraIds(user)).containsExactly(camera);
    }

    @Test
    void claimingOwnCameraAgainIs200() {
        String camera = uniqueCamera();
        String secret = secretOf(provision(admin, camera));
        String user = newUser();
        claim(user, camera, secret);

        assertThat(claim(user, camera, secret).getStatusCode().value()).isEqualTo(200);   // 재시도 안전
        assertThat(cameraIds(user)).containsExactly(camera);
    }

    @Test
    void failuresAreIndistinguishable() {
        String camera = uniqueCamera();
        String secret = secretOf(provision(admin, camera));
        String owner = newUser();
        claim(owner, camera, secret);
        String other = newUser();

        ResponseEntity<Map> unknown = claim(other, uniqueCamera(), secret);          // 없는 카메라
        ResponseEntity<Map> wrongSecret = claim(other, camera, "wrong-secret-value");   // 틀린 기기 비밀번호
        ResponseEntity<Map> ownedByOther = claim(other, camera, secret);              // 이미 남의 것

        for (ResponseEntity<Map> res : List.of(unknown, wrongSecret, ownedByOther)) {
            assertThat(res.getStatusCode().value()).isEqualTo(400);
            assertThat(res.getBody().get("detail")).isEqualTo(CLAIM_FAILED);
        }
        // 주인은 그대로, 다른 사용자 목록은 비어 있음
        assertThat(cameraIds(owner)).containsExactly(camera);
        assertThat(cameraIds(other)).isEmpty();
    }

    @Test
    void concurrentClaimsHaveOneWinner() throws Exception {
        String camera = uniqueCamera();
        String secret = secretOf(provision(admin, camera));
        String a = newUser();
        String b = newUser();

        // 한계(정직하게): 두 요청이 실제로 겹친다는 보장은 없다 — 동시성은 행 잠금(FOR UPDATE)이 보장하고, 이 테스트는 회귀 방지
        CompletableFuture<Integer> ra = CompletableFuture.supplyAsync(() -> claim(a, camera, secret).getStatusCode().value());
        CompletableFuture<Integer> rb = CompletableFuture.supplyAsync(() -> claim(b, camera, secret).getStatusCode().value());

        assertThat(List.of(ra.get(), rb.get())).containsExactlyInAnyOrder(201, 400);
        assertThat(jdbc.sql("select count(*) from cameras where camera_id = :c and owner_id is not null")
                .param("c", camera).query(Integer.class).single()).isEqualTo(1);
    }

    @Test
    void adminCannotClaimOrListCameras() {
        String camera = uniqueCamera();
        String secret = secretOf(provision(admin, camera));

        assertThat(claim(admin, camera, secret).getStatusCode().value()).isEqualTo(403);
        assertThat(http.get().uri("/api/cameras").header(HttpHeaders.AUTHORIZATION, "Bearer " + admin)
                .retrieve().toBodilessEntity().getStatusCode().value()).isEqualTo(403);
    }

    // ---------------------------------------------------------------- helpers

    static String uniqueCamera() {
        return "cam-" + UUID.randomUUID();
    }

    private String newUser() {
        String name = "u" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        int status = http.post().uri("/api/auth/signup").contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("username", name, "password", PASSWORD, "privacyConsent", true))
                .retrieve().toBodilessEntity().getStatusCode().value();
        assertThat(status).isEqualTo(201);
        return login(name, PASSWORD);
    }

    private String login(String username, String password) {
        ResponseEntity<Map> res = http.post().uri("/api/auth/login").contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("username", username, "password", password))
                .retrieve().toEntity(Map.class);
        assertThat(res.getStatusCode().value()).as("login " + username).isEqualTo(200);
        return (String) res.getBody().get("access_token");
    }

    private ResponseEntity<Map> provision(String token, String cameraId) {
        RestClient.RequestBodySpec req = http.post().uri("/api/admin/cameras").contentType(MediaType.APPLICATION_JSON);
        if (token != null) {
            req = req.header(HttpHeaders.AUTHORIZATION, "Bearer " + token);
        }
        return req.body(Map.of("cameraId", cameraId)).retrieve().toEntity(Map.class);
    }

    private static String secretOf(ResponseEntity<Map> provisioned) {
        assertThat(provisioned.getStatusCode().value()).isEqualTo(201);
        return (String) provisioned.getBody().get("deviceSecret");
    }

    private ResponseEntity<Map> claim(String token, String cameraId, String secret) {
        return http.post().uri("/api/cameras").contentType(MediaType.APPLICATION_JSON)
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                .body(Map.of("cameraId", cameraId, "deviceSecret", secret))
                .retrieve().toEntity(Map.class);
    }

    @SuppressWarnings("unchecked")
    private List<String> cameraIds(String token) {
        ResponseEntity<List> res = http.get().uri("/api/cameras").header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                .retrieve().toEntity(List.class);
        assertThat(res.getStatusCode().value()).isEqualTo(200);
        return ((List<Map<String, Object>>) res.getBody()).stream().map(m -> (String) m.get("cameraId")).toList();
    }
}
