package com.spatialcam.server.auth;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

import com.spatialcam.server.TestcontainersConfiguration;

/**
 * 실패 시도 제한의 HTTP 계약과 경로별 키(로그인·비밀번호 찾기·카메라 등록): 실제 Tomcat + Postgres.
 *
 * <p>한도는 시험용으로 낮춘다(쌍 3 · 대상 5 · IP 8). 클라이언트 IP 는 X-Forwarded-For 로 준다 — 시험 클라이언트는 loopback 이라
 * RemoteIpValve(server.forward-headers-strategy=native)가 믿는 내부망 peer 다. 시험마다 새 IP 를 써서 IP 카운터가 서로 섞이지 않게 한다.
 * 외부 peer 의 X-Forwarded-For 를 무시하는 쪽은 Tomcat 기본 동작이라 여기서 재현하지 않는다(배포 체크리스트: 앱 포트 비공개).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.grpc.server.port=0",
        "spatialcam.auth.admin-password=" + AttemptLimitApiTests.ADMIN_PASSWORD,
        "spatialcam.auth.jwt-secret=dGVzdC1qd3Qtc2VjcmV0LTAxMjM0NTY3ODlhYmNkZWY=",
        "spatialcam.auth.attempts.login.pair.max=3",
        "spatialcam.auth.attempts.login.subject.max=5",
        "spatialcam.auth.attempts.login.ip.max=8",
        "spatialcam.auth.attempts.recovery.pair.max=3",
        "spatialcam.auth.attempts.recovery.subject.max=5",
        "spatialcam.auth.attempts.recovery.ip.max=8",
        "spatialcam.auth.attempts.claim.pair.max=3",
        "spatialcam.auth.attempts.claim.subject.max=5",
        "spatialcam.auth.attempts.claim.ip.max=8"
})
@Import(TestcontainersConfiguration.class)
@ExtendWith(OutputCaptureExtension.class)
class AttemptLimitApiTests {

    static final String ADMIN_PASSWORD = "attempt-test-admin";
    static final String PASSWORD = "quiet-lake-morning";
    private static final AtomicInteger NEXT_IP = new AtomicInteger();

    @Value("${local.server.port}")
    int port;

    private RestClient http;
    private String username;

    /** 시험마다 겹치지 않는 클라이언트 IP(198.18.0.0/15 — 벤치마크용 대역). */
    private static String freshIp() {
        int n = NEXT_IP.getAndIncrement();
        return "198.18." + (n / 250) + "." + (n % 250 + 1);
    }

    @BeforeEach
    void setUp() {
        // JDK HttpClient 고정: classpath 에 Apache HttpClient 5 가 있으면 RestClient 가 그것을 고르는데, 그 기본 재시도 전략은
        // 429 를 받으면 Retry-After(최대 900초)만큼 기다렸다가 다시 보낸다 — 잠금이 풀린 뒤의 응답을 보게 된다.
        http = RestClient.builder()
                .requestFactory(new JdkClientHttpRequestFactory())
                .baseUrl("http://localhost:" + port)
                .defaultStatusHandler(HttpStatusCode::isError, (req, res) -> { })
                .build();
        username = newUser();
    }

    @Test
    void aLockedLoginAnswers429WithRetryAfterAndTheProblemBody(CapturedOutput output) {
        String ip = freshIp();
        for (int i = 0; i < 3; i++) {
            assertThat(login(username, "wrong-password-" + i, ip).getStatusCode().value()).isEqualTo(401);
        }

        ResponseEntity<Map> locked = login(username, PASSWORD, ip);              // 잠금 중엔 맞는 비밀번호도

        assertThat(locked.getStatusCode().value()).isEqualTo(429);
        long retryAfter = Long.parseLong(locked.getHeaders().getFirst(HttpHeaders.RETRY_AFTER));
        assertThat(retryAfter).isBetween(1L, 900L);
        assertThat(locked.getHeaders().getContentType().isCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON)).isTrue();
        assertThat(locked.getBody())
                .containsEntry("type", "urn:spatialcam:problem:too-many-attempts")
                .containsEntry("title", "Too many attempts")
                .containsEntry("status", 429)
                .containsEntry("detail", "too many attempts, try again later");
        assertThat(((Number) locked.getBody().get("retryAfterSeconds")).longValue()).isEqualTo(retryAfter);
        assertThat(String.valueOf(locked.getBody())).doesNotContain(username).doesNotContain("pair");
        // 잠금 시작만 1줄, IP 는 남기지 않는다
        assertThat(output).contains("login attempts locked").doesNotContain(ip);

        // 다른 IP 의 같은 계정은 쌍 한도에 걸리지 않는다 — 앱이 X-Forwarded-For 의 클라이언트 IP 를 읽는다
        assertThat(login(username, PASSWORD, freshIp()).getStatusCode().value()).isEqualTo(200);
    }

    @Test
    void unknownUsernamesLockAtTheSameAttempt() {
        String ip = freshIp();
        String ghost = "ghost" + UUID.randomUUID().toString().substring(0, 8);
        for (int i = 0; i < 3; i++) {
            assertThat(login(ghost, PASSWORD, ip).getStatusCode().value()).isEqualTo(401);
        }
        assertThat(login(ghost, PASSWORD, ip).getStatusCode().value()).isEqualTo(429);   // 있는 계정과 같은 시점
    }

    @Test
    void aSuccessClearsTheAccountCounters() {
        String ip = freshIp();
        login(username, "wrong-1", ip);
        login(username, "wrong-2", ip);
        assertThat(login(username, PASSWORD, ip).getStatusCode().value()).isEqualTo(200);
        login(username, "wrong-3", ip);
        login(username, "wrong-4", ip);

        assertThat(login(username, PASSWORD, ip).getStatusCode().value()).isEqualTo(200);   // 합치면 4번이지만 성공이 비웠다
    }

    @Test
    void theAccountLimitCatchesAttacksSpreadOverAddresses() {
        for (int i = 0; i < 5; i++) {
            assertThat(login(username, "wrong-" + i, freshIp()).getStatusCode().value()).isEqualTo(401);
        }
        assertThat(login(username, PASSWORD, freshIp()).getStatusCode().value()).isEqualTo(429);
    }

    @Test
    void caseVariantsShareTheCounter() {
        String ip = freshIp();
        login(username.toUpperCase(), "wrong-1", ip);
        login(" " + username.toUpperCase(), "wrong-2", ip);
        login(username, "wrong-3", ip);

        assertThat(login(username, PASSWORD, ip).getStatusCode().value()).isEqualTo(429);
    }

    @Test
    void theAddressLimitCatchesUsernameRotation() {
        String ip = freshIp();
        for (int i = 0; i < 8; i++) {
            assertThat(login("rotate" + i + UUID.randomUUID().toString().substring(0, 6), PASSWORD, ip)
                    .getStatusCode().value()).isEqualTo(401);
        }
        assertThat(login(username, PASSWORD, ip).getStatusCode().value()).isEqualTo(429);   // 아직 한 번도 안 틀린 계정도
    }

    @Test
    void recoveryIsLimitedPerCameraBeforeTheSecretIsChecked() {
        String[] camera = provision();
        String ip = freshIp();
        for (int i = 0; i < 3; i++) {
            assertThat(recover(camera[0], "wrong-secret-" + i, ip).getStatusCode().value()).isEqualTo(400);
        }
        assertThat(recover(camera[0], camera[1], ip).getStatusCode().value()).isEqualTo(429);
    }

    @Test
    void claimIsLimitedPerUserAndCameraNotPerAddress() {
        String[] camera = provision();
        String token = token(username);
        for (int i = 0; i < 3; i++) {
            assertThat(claim(token, camera[0], "wrong-secret-" + i, freshIp()).getStatusCode().value()).isEqualTo(400);
        }
        // 쌍 = (사용자, 카메라) — IP 를 바꿔도 같은 사용자는 잠겨 있다
        assertThat(claim(token, camera[0], camera[1], freshIp()).getStatusCode().value()).isEqualTo(429);
        // 다른 사용자는 영향 없음(남이 틀려서 내 등록이 막히지 않는다)
        assertThat(claim(token(newUser()), camera[0], camera[1], freshIp()).getStatusCode().value()).isEqualTo(201);
    }

    private String newUser() {
        String name = "u" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        assertThat(post("/api/auth/signup", null, null,
                Map.of("username", name, "password", PASSWORD, "privacyConsent", true)).getStatusCode().value())
                .isEqualTo(201);
        return name;
    }

    private String token(String user) {
        return login(user, PASSWORD, freshIp()).getBody().get("access_token").toString();
    }

    /** @return {cameraId, deviceSecret} */
    private String[] provision() {
        String admin = login("admin", ADMIN_PASSWORD, freshIp()).getBody().get("access_token").toString();
        String camera = "cam-" + UUID.randomUUID();
        String secret = post("/api/admin/cameras", admin, null, Map.of("cameraId", camera))
                .getBody().get("deviceSecret").toString();
        return new String[] {camera, secret};
    }

    private ResponseEntity<Map> login(String user, String password, String ip) {
        return post("/api/auth/login", null, ip, Map.of("username", user, "password", password));
    }

    private ResponseEntity<Map> recover(String cameraId, String secret, String ip) {
        return post("/api/auth/recovery", null, ip, Map.of("cameraId", cameraId, "deviceSecret", secret));
    }

    private ResponseEntity<Map> claim(String token, String cameraId, String secret, String ip) {
        return post("/api/cameras", token, ip, Map.of("cameraId", cameraId, "deviceSecret", secret));
    }

    private ResponseEntity<Map> post(String uri, String bearer, String ip, Map<String, ?> body) {
        var req = http.post().uri(uri).contentType(MediaType.APPLICATION_JSON);
        if (bearer != null) {
            req = req.header(HttpHeaders.AUTHORIZATION, "Bearer " + bearer);
        }
        if (ip != null) {
            req = req.header("X-Forwarded-For", ip);
        }
        return req.body(body).retrieve().toEntity(Map.class);
    }
}
