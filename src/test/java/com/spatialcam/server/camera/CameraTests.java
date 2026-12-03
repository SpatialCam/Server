package com.spatialcam.server.camera;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionTemplate;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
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
@ExtendWith(OutputCaptureExtension.class)
class CameraTests {

    static final String ADMIN_PASSWORD = "camera-test-admin-pw";
    static final String PASSWORD = "quiet-lake-morning";
    static final String CLAIM_FAILED = "invalid camera id or device secret";

    @Value("${local.server.port}")
    int port;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    CameraIdOverlapCheck overlapCheck;

    @Autowired
    TransactionTemplate tx;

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

    // ---------------------------------------------------------------- '-' 경계로 겹치는 id (검토 S1, event_id 접두어 검사)

    /** 양방향: 새 id 가 기존 id 아래("기존-…")든 위(기존이 "새-…")든 409, 상대 id 를 응답에 싣지 않고 행도 만들지 않는다. */
    @Test
    void anIdOverlappingAnExistingOneAtADashIsRefusedBothWays() {
        String parent = nestBase();
        secretOf(provision(admin, parent));
        assertOverlapRefused(parent + "-2", parent);
        assertOverlapRefused(parent + "-2-x", parent);

        String child = nestBase() + "-1-2";
        secretOf(provision(admin, child));
        String shorter = child.substring(0, child.length() - 2);               // "<base>-1" 은 "<base>-1-2" 의 위
        assertOverlapRefused(shorter, child);
        assertOverlapRefused(child.substring(0, child.indexOf('-')), child);    // "<base>" 도 위
    }

    /** 주인이 누구든(주인 없음 / 다른 사용자 / 같은 사용자 계정으로 claim 된 카메라) 같은 409 — 주인 여부가 응답을 바꾸지 않는다. */
    @Test
    void overlapIsRefusedWhoeverOwnsTheExistingCamera() {
        String a = newUser();
        String b = newUser();
        String owned = nestBase();
        claimOk(a, owned, secretOf(provision(admin, owned)));
        String other = nestBase();
        claimOk(b, other, secretOf(provision(admin, other)));
        String unclaimed = nestBase();
        secretOf(provision(admin, unclaimed));

        for (String existing : List.of(owned, other, unclaimed)) {
            assertOverlapRefused(existing + "-9", existing);
        }
        assertThat(cameraIds(a)).containsExactly(owned);                        // 기존 카메라는 그대로
        assertThat(cameraIds(b)).containsExactly(other);
    }

    /** 겹치지 않는 비슷한 id 는 허용: 구분자 '-' 가 경계에 없으면 접두어 검사가 가를 수 있다. 대소문자는 구분(접두어 검사와 같다). */
    @Test
    void similarIdsWithoutADashBoundaryAreAllowed() {
        String base = nestBase();
        secretOf(provision(admin, base));
        for (String id : List.of(base + "0", base + "_2", base + ".2", base + ":2", base.toUpperCase() + "-2")) {
            assertThat(provision(admin, id).getStatusCode().value()).as(id).isEqualTo(201);
        }
        String cam1 = nestBase() + "-1";
        secretOf(provision(admin, cam1));
        assertThat(provision(admin, cam1 + "0").getStatusCode().value()).isEqualTo(201);   // cam-1 과 cam-10
    }

    /**
     * 동시 출고: 겹치는 두 id 를 여러 번 동시에 보내도 둘 다 만들어지는 일이 없다(advisory lock 직렬화). 한계(정직하게): 요청이
     * 실제로 겹친다는 보장은 없다 — 보장은 잠금이 하고 이 테스트는 회귀 방지.
     */
    @Test
    void concurrentOverlappingProvisionsNeverBothSucceed() throws Exception {
        for (int round = 0; round < 10; round++) {
            String base = nestBase();
            List<String> ids = List.of(base, base + "-1", base + "-1-2", base + "-3");
            List<CompletableFuture<Integer>> calls = ids.stream()
                    .map(id -> CompletableFuture.supplyAsync(() -> provision(admin, id).getStatusCode().value()))
                    .toList();
            List<Integer> codes = new java.util.ArrayList<>();
            for (CompletableFuture<Integer> c : calls) {
                codes.add(c.get(30, java.util.concurrent.TimeUnit.SECONDS));
            }
            assertThat(codes).as("round " + round).allMatch(c -> c == 201 || c == 409).contains(201);
            List<String> created = jdbc.sql("select camera_id from cameras where camera_id = :b or camera_id like :p")
                    .param("b", base).param("p", base + "-%").query(String.class).list();
            assertThat(created).as("round " + round).hasSize((int) codes.stream().filter(c -> c == 201).count());
            for (String x : created) {
                for (String y : created) {
                    assertThat(y.startsWith(x + "-")).as(x + " / " + y).isFalse();
                }
            }
        }
    }

    /**
     * 결정적 확인(검토 A1): 시험 트랜잭션이 출고 잠금 (PROVISION_LOCK, 0) 을 쥔 동안 출고 요청은 그 잠금에서 기다리고(pg_locks
     * not granted), 그 사이 시험이 넣은 겹치는 행을 잠금이 풀린 뒤 보고 409 를 낸다 — 잠금이 빠지거나 검사가 잠금 앞으로 가면 실패한다.
     */
    @Test
    void provisioningWaitsForTheLockAndThenSeesTheCommittedOverlap() throws Exception {
        String base = nestBase();
        AtomicReference<CompletableFuture<Integer>> call = new AtomicReference<>();
        AtomicBoolean waited = new AtomicBoolean();
        tx.executeWithoutResult(status -> {
            jdbc.sql("select pg_advisory_xact_lock(:ns, 0)").param("ns", JdbcCameraStore.PROVISION_LOCK)
                    .query((rs, n) -> 1).single();
            call.set(CompletableFuture.supplyAsync(() -> provision(admin, base + "-1").getStatusCode().value()));
            long until = System.nanoTime() + Duration.ofSeconds(15).toNanos();
            while (System.nanoTime() < until && !waited.get()) {
                // 두 int 키 advisory lock: classid = 첫 키(네임스페이스), objid = 둘째 키(0), objsubid = 2
                waited.set(jdbc.sql("""
                                select count(*) from pg_locks
                                where locktype = 'advisory' and not granted and objsubid = 2
                                  and classid::bigint = :ns and objid::bigint = 0""")
                        .param("ns", JdbcCameraStore.PROVISION_LOCK).query(Integer.class).single() > 0);
                if (!waited.get()) {
                    LockSupport.parkNanos(20_000_000L);
                }
            }
            assertThat(call.get()).as("provision must still be blocked").isNotDone();
            jdbc.sql("insert into cameras (camera_id, secret_hash) values (:c, 'x')").param("c", base).update();
        });
        assertThat(waited.get()).as("provision waited on the advisory lock").isTrue();
        assertThat(call.get().get(30, java.util.concurrent.TimeUnit.SECONDS)).isEqualTo(409);
        assertThat(jdbc.sql("select count(*) from cameras where camera_id = :c").param("c", base + "-1")
                .query(Integer.class).single()).isZero();
    }

    /** 이 검사 이전에 저장된 겹치는 쌍은 기동 시 경고(마이그레이션으로 거부하지 않는다). */
    @Test
    void existingOverlappingPairsAreWarnedAboutAtStartup(CapturedOutput output) {
        String parent = nestBase();
        jdbc.sql("insert into cameras (camera_id, secret_hash) values (:a, 'x'), (:b, 'x')")
                .param("a", parent).param("b", parent + "-2").update();          // 검사 이전 출고를 흉내

        overlapCheck.warnAboutOverlappingIds();

        assertThat(output.getOut()).contains("'" + parent + "' is a prefix of '" + parent + "-2'");
    }

    private void assertOverlapRefused(String id, String existing) {
        ResponseEntity<Map> res = provision(admin, id);
        assertThat(res.getStatusCode().value()).as(id).isEqualTo(409);
        assertThat((String) res.getBody().get("detail")).as(id).isEqualTo(CameraService.OVERLAP_DETAIL)
                .doesNotContain(existing);
        assertThat(jdbc.sql("select count(*) from cameras where camera_id = :c").param("c", id)
                .query(Integer.class).single()).as(id).isZero();
    }

    private void claimOk(String token, String cameraId, String secret) {
        assertThat(claim(token, cameraId, secret).getStatusCode().value()).isEqualTo(201);
    }

    /** 다른 테스트의 "cam-…" 과 겹치지 않는 고유 바탕 id(구분자 없음). */
    private static String nestBase() {
        return "nest" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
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
