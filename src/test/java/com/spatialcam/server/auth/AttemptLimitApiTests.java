package com.spatialcam.server.auth;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.tomcat.autoconfigure.TomcatServerProperties;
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

    @Autowired
    TomcatServerProperties tomcat;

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
    void aCaseVariantAccountCannotClearTheVictimsCounters() {
        // 검토 M1: 조회는 정확히 일치("Victim" ≠ "victim") — 공격자가 소문자 계정으로 성공해도 피해자 카운터는 그대로
        String victim = "V" + UUID.randomUUID().toString().replace("-", "").substring(0, 12).toUpperCase();
        String attacker = victim.toLowerCase();
        signup(victim);
        signup(attacker);
        String ip = freshIp();
        login(victim, "wrong-1", ip);
        login(victim, "wrong-2", ip);
        assertThat(login(attacker, PASSWORD, ip).getStatusCode().value()).isEqualTo(200);
        assertThat(login(victim, "wrong-3", ip).getStatusCode().value()).isEqualTo(401);

        assertThat(login(victim, PASSWORD, ip).getStatusCode().value()).isEqualTo(429);
        assertThat(login(attacker, PASSWORD, ip).getStatusCode().value()).isEqualTo(200);   // 다른 계정 = 다른 카운터
    }

    @Test
    void aSuccessfulLoginKeepsTheAddressCounter() {
        String ip = freshIp();
        for (int i = 0; i < 7; i++) {
            login("probe" + i + UUID.randomUUID().toString().substring(0, 6), PASSWORD, ip);
        }
        assertThat(login(username, PASSWORD, ip).getStatusCode().value()).isEqualTo(200);   // IP 카운터는 지우지 않는다
        assertThat(login("probe-last" + UUID.randomUUID().toString().substring(0, 6), PASSWORD, ip)
                .getStatusCode().value()).isEqualTo(401);                                     // IP 8번째 실패 → 잠김

        assertThat(login(username, PASSWORD, ip).getStatusCode().value()).isEqualTo(429);
    }

    @Test
    void failedLoginLogsDoNotContainTheTypedUsername(CapturedOutput output) {
        String typedSecret = "Pw" + UUID.randomUUID().toString().substring(0, 8);   // 아이디 칸에 비밀번호를 친 경우
        String ip = freshIp();
        for (int i = 0; i < 3; i++) {
            login(typedSecret, PASSWORD, ip);
        }
        assertThat(output).contains("login failed").contains("login attempts locked").doesNotContain(typedSecret);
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
    void anUnknownCameraLocksRecoveryAtTheSameAttempt() {
        String ghost = "cam-" + UUID.randomUUID();
        String ip = freshIp();
        for (int i = 0; i < 3; i++) {
            assertThat(recover(ghost, "wrong-secret-" + i, ip).getStatusCode().value()).isEqualTo(400);
        }
        assertThat(recover(ghost, "wrong-secret-x", ip).getStatusCode().value()).isEqualTo(429);   // 있는 카메라와 같은 시점
    }

    @Test
    void aRecoverySuccessClearsTheCameraCounters() {
        String[] camera = claimed(token(username));
        String ip = freshIp();
        recover(camera[0], "wrong-secret-1", ip);
        recover(camera[0], "wrong-secret-2", ip);
        assertThat(recover(camera[0], camera[1], ip).getStatusCode().value()).isEqualTo(200);
        recover(camera[0], "wrong-secret-3", ip);
        recover(camera[0], "wrong-secret-4", ip);

        assertThat(recover(camera[0], camera[1], ip).getStatusCode().value()).isEqualTo(200);   // 합치면 4번이지만 성공이 비웠다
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

    @Test
    void reclaimingMyOwnCameraDoesNotResetTheAccountCounter() {
        // 검토 S1: 이미 내 카메라 재등록(항상 200)이 userId 카운터를 지우면 한도 직전마다 리셋 수단이 된다
        String token = token(username);
        String[] mine = claimed(token);
        for (int i = 0; i < 4; i++) {                                     // 카메라마다 쌍 1번 — 대상(userId)만 4까지 쌓인다
            assertThat(claim(token, provision()[0], "wrong-secret", freshIp()).getStatusCode().value()).isEqualTo(400);
        }
        assertThat(claim(token, mine[0], mine[1], freshIp()).getStatusCode().value()).isEqualTo(200);
        assertThat(claim(token, provision()[0], "wrong-secret", freshIp()).getStatusCode().value()).isEqualTo(400);   // 5번째

        String[] fresh = provision();
        assertThat(claim(token, fresh[0], fresh[1], freshIp()).getStatusCode().value()).isEqualTo(429);
    }

    @Test
    void theRightSecretForSomeoneElsesCameraCountsAsAFailure() {
        String[] taken = claimed(token(newUser()));
        String token = token(username);
        for (int i = 0; i < 3; i++) {
            assertThat(claim(token, taken[0], taken[1], freshIp()).getStatusCode().value()).isEqualTo(400);
        }
        assertThat(claim(token, taken[0], taken[1], freshIp()).getStatusCode().value()).isEqualTo(429);
    }

    @Test
    void aWrongSecretForAnUnclaimedCameraCountsAsAFailure() {
        String[] camera = provision();
        String token = token(username);
        for (int i = 0; i < 3; i++) {
            assertThat(claim(token, camera[0], "wrong-secret-" + i, freshIp()).getStatusCode().value()).isEqualTo(400);
        }
        assertThat(claim(token, camera[0], camera[1], freshIp()).getStatusCode().value()).isEqualTo(429);   // 주인 없음이어도
    }

    @Test
    void controlCharactersInIdentifiersAreCountedFailuresNotServerErrors() {
        // Postgres text 는 NUL 을 받지 않는다 — 조회 전에 걸러 "없는 계정·카메라" 와 같게 답하고 센다(검토 nit)
        String ip = freshIp();
        String nul = "ghost\u0000x";
        for (int i = 0; i < 3; i++) {
            assertThat(login(nul, PASSWORD, ip).getStatusCode().value()).isEqualTo(401);
        }
        assertThat(login(nul, PASSWORD, ip).getStatusCode().value()).isEqualTo(429);

        String other = freshIp();
        assertThat(recover("cam-\u0000x", "secret", other).getStatusCode().value()).isEqualTo(400);
        assertThat(claim(token(username), "cam-\u0000x", "secret", other).getStatusCode().value()).isEqualTo(400);
        assertThat(login("tab\tname", PASSWORD, other).getStatusCode().value()).isEqualTo(401);
    }

    @Test
    void onlyLoopbackPeersAreTrustedForForwardedAddresses() {
        // 검토 S2: Tomcat 기본값(사설 대역 전체)이 아니라 loopback 만 — 배포에서는 TRUSTED_PROXIES 로 nginx 쪽 주소를 준다
        java.util.regex.Pattern trusted = java.util.regex.Pattern.compile(tomcat.getRemoteip().getInternalProxies());
        assertThat(trusted.matcher("127.0.0.1").matches()).isTrue();
        assertThat(trusted.matcher("0:0:0:0:0:0:0:1").matches()).isTrue();
        assertThat(trusted.matcher("10.0.0.5").matches()).isFalse();
        assertThat(trusted.matcher("172.17.0.1").matches()).isFalse();
        assertThat(trusted.matcher("192.168.0.10").matches()).isFalse();
        assertThat(trusted.matcher("100.64.0.1").matches()).isFalse();
    }

    private String newUser() {
        String name = "u" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        signup(name);
        return name;
    }

    private void signup(String name) {
        assertThat(post("/api/auth/signup", null, null,
                Map.of("username", name, "password", PASSWORD, "privacyConsent", true)).getStatusCode().value())
                .isEqualTo(201);
    }

    /** 이 사용자 계정에 붙인 카메라. @return {cameraId, deviceSecret} */
    private String[] claimed(String token) {
        String[] camera = provision();
        assertThat(claim(token, camera[0], camera[1], freshIp()).getStatusCode().value()).isEqualTo(201);
        return camera;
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
