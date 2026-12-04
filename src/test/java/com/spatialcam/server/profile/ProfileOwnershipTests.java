package com.spatialcam.server.profile;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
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
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.client.RestClient;

import com.spatialcam.server.TestcontainersConfiguration;
import com.spatialcam.server.unknown.UnknownDetection;
import com.spatialcam.server.unknown.UnknownStore;

/**
 * 다중 사용자 데이터 격리 통합 테스트 (4d-1c): 사용자는 자기 카메라의 후보·프로필만 보고 바꾼다.
 *
 * <p>준비: alice 는 카메라 A, bob 은 카메라 B 를 소유. A 에서 감지된 Unknown 과 alice 의 프로필을 만든 뒤,
 * bob 이 그것들에 손대는 모든 경로가 "없는 것" 처럼(404) 동작하는지 본다. 403 이 아니라 404 인 이유: 403 은 그 id 가
 * 존재한다는 사실을 알려 준다. 스냅샷은 없이 만든다 — 격리만 보므로 스토리지 컨테이너가 필요 없다.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.grpc.server.port=0",
        "spatialcam.auth.admin-password=" + ProfileOwnershipTests.ADMIN_PASSWORD,
        "spatialcam.auth.jwt-secret=dGVzdC1qd3Qtc2VjcmV0LTAxMjM0NTY3ODlhYmNkZWY="
})
@Import(TestcontainersConfiguration.class)
class ProfileOwnershipTests {

    static final String ADMIN_PASSWORD = "ownership-test-admin";
    static final String PASSWORD = "quiet-owner-river";

    @Value("${local.server.port}")
    int port;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    UnknownStore unknownStore;

    private RestClient http;
    private String alice;
    private String bob;
    private String cameraA;
    private String cameraB;

    @BeforeEach
    void setUp() {
        http = RestClient.builder().baseUrl("http://localhost:" + port)
                .defaultStatusHandler(HttpStatusCode::isError, (req, res) -> { }).build();
        String aliceName = newUser();
        String bobName = newUser();
        alice = login(aliceName, PASSWORD);
        bob = login(bobName, PASSWORD);
        cameraA = "cam-a-" + UUID.randomUUID();
        cameraB = "cam-b-" + UUID.randomUUID();
        own(aliceName, cameraA);
        own(bobName, cameraB);
    }

    @Test
    void listsShowOnlyMyCameras() {
        String a = seed(cameraA, "unknown-1");
        String b = seed(cameraB, "unknown-1");
        String profileA = register(alice, "엄마", a);

        assertThat(eventIds(unknowns(bob))).contains(b).doesNotContain(a);
        assertThat(eventIds(unknowns(alice))).doesNotContain(b);   // a 는 등록돼서 후보에서 빠짐
        assertThat(profileIds(bob)).doesNotContain(profileA);
        assertThat(profileIds(alice)).containsExactly(profileA);
    }

    @Test
    void othersProfileBehavesAsNonexistent() {
        String alicesUnknown = seed(cameraA, "unknown-2");
        String profileA = register(alice, "엄마", alicesUnknown);
        String bobsUnknown = seed(cameraB, "unknown-2");

        int rename = http.patch().uri("/api/profiles/" + profileA).header(HttpHeaders.AUTHORIZATION, "Bearer " + bob)
                .contentType(MediaType.APPLICATION_JSON).body(Map.of("name", "x"))
                .retrieve().toBodilessEntity().getStatusCode().value();
        int attach = post(bob, "/api/profiles/" + profileA + "/unknowns", Map.of("unknownEventIds", List.of(bobsUnknown)))
                .getStatusCode().value();
        int delete = http.delete().uri("/api/profiles/" + profileA).header(HttpHeaders.AUTHORIZATION, "Bearer " + bob)
                .retrieve().toBodilessEntity().getStatusCode().value();

        int detach = http.delete().uri("/api/profiles/" + profileA + "/unknowns/" + alicesUnknown)
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + bob).retrieve().toBodilessEntity().getStatusCode().value();

        assertThat(List.of(rename, attach, delete, detach)).containsOnly(404);
        // 아무것도 바뀌지 않았다: 이름·version 그대로, bob 의 Unknown 도 여전히 후보
        Map<String, Object> row = jdbc.sql("select name, version, deleted from profiles where profile_id = ?")
                .param(profileA).query().singleRow();
        assertThat(row).containsEntry("name", "엄마").containsEntry("version", 1L).containsEntry("deleted", false);
        assertThat(eventIds(unknowns(bob))).contains(bobsUnknown);
    }

    /** R2 경로(독립 검토 S3): 남의 프로필의 후보 목록·대표 사진 → 404, 아무것도 바뀌지 않는다. */
    @Test
    void othersProfileR2RoutesBehaveAsNonexistent() {
        String alicesUnknown = seed(cameraA, "unknown-4");
        String profileA = register(alice, "엄마", alicesUnknown);

        int list = call(bob, HttpMethod.GET, "/api/profiles/" + profileA + "/unknowns", null);
        int pin = call(bob, HttpMethod.PUT, "/api/profiles/" + profileA + "/snapshot", Map.of("eventId", alicesUnknown));
        int unpin = call(bob, HttpMethod.DELETE, "/api/profiles/" + profileA + "/snapshot", null);
        int crop = call(bob, HttpMethod.PUT, "/api/profiles/" + profileA + "/snapshot", Map.of("eventId", alicesUnknown,
                "crop", Map.of("x", 0.1, "y", 0.1, "w", 0.5, "h", 0.5)));

        assertThat(List.of(list, pin, unpin, crop)).containsOnly(404);
        assertThat(jdbc.sql("select snapshot_event_id is null and snapshot_crop_x is null from profiles where profile_id = ?")
                .param(profileA).query(Boolean.class).single()).isTrue();
    }

    /** 내 프로필에 남의 카메라 후보 id 로 빼기·대표 지정 → 404(없는 후보와 같은 응답). 본문 없음·eventId 없음 → 400. */
    @Test
    void othersCandidateOnMyProfileIsNonexistentAndBadBodiesAre400() {
        String alicesUnknown = seed(cameraA, "unknown-5");
        register(alice, "엄마", alicesUnknown);
        String bobsProfile = register(bob, "아빠", seed(cameraB, "unknown-5"));

        int detach = call(bob, HttpMethod.DELETE, "/api/profiles/" + bobsProfile + "/unknowns/" + alicesUnknown, null);
        int pin = call(bob, HttpMethod.PUT, "/api/profiles/" + bobsProfile + "/snapshot", Map.of("eventId", alicesUnknown));
        int noBody = call(bob, HttpMethod.PUT, "/api/profiles/" + bobsProfile + "/snapshot", null);
        int noEventId = call(bob, HttpMethod.PUT, "/api/profiles/" + bobsProfile + "/snapshot", Map.of());

        assertThat(List.of(detach, pin)).containsOnly(404);
        assertThat(List.of(noBody, noEventId)).containsOnly(400);
    }

    @Test
    void othersUnknownsBehaveAsNonexistent() {
        String aliceUnknown = seed(cameraA, "unknown-3");
        String bobsProfile = register(bob, "아빠", seed(cameraB, "unknown-3"));

        // 남의 Unknown 으로 새 프로필 등록 → 404 (없는 Unknown 과 같은 응답)
        ResponseEntity<Map> registerOthers = post(bob, "/api/profiles",
                Map.of("name", "남", "unknownEventIds", List.of(aliceUnknown)));
        ResponseEntity<Map> registerMissing = post(bob, "/api/profiles",
                Map.of("name", "남", "unknownEventIds", List.of("no-such-event")));
        assertThat(registerOthers.getStatusCode().value()).isEqualTo(404);
        assertThat(registerMissing.getStatusCode().value()).isEqualTo(404);

        // 남의 Unknown 을 내 프로필에 붙이기 → 404
        assertThat(post(bob, "/api/profiles/" + bobsProfile + "/unknowns",
                Map.of("unknownEventIds", List.of(aliceUnknown))).getStatusCode().value()).isEqualTo(404);

        // alice 의 Unknown 은 그대로 alice 의 후보
        assertThat(jdbc.sql("select profile_id is null from unknowns where event_id = ?").param(aliceUnknown)
                .query(Boolean.class).single()).isTrue();
        assertThat(eventIds(unknowns(alice))).contains(aliceUnknown);
    }

    @Test
    @SuppressWarnings("unchecked")
    void suggestionNeverResolvesToSomeoneElsesPerson() {
        // bob 의 카메라에서 unknown-7 이 "엄마" 로 등록됨. alice 의 엣지도 우연히 같은 로컬 id 를 쓰고,
        // (잘못된·위조된) 엣지가 bob 의 프로필 id 를 직접 보내는 경우까지 — 어느 쪽도 bob 의 사람으로 풀리면 안 된다.
        String bobsMom = register(bob, "엄마", seed(cameraB, "unknown-7"));
        String viaLocal = seedSuggesting(cameraA, "unknown-20", "unknown-7");
        String viaForeignId = seedSuggesting(cameraA, "unknown-21", bobsMom);

        Map<Object, Map<String, Object>> byEvent = new java.util.HashMap<>();
        for (Map<String, Object> u : unknowns(alice)) {
            byEvent.put(u.get("eventId"), (Map<String, Object>) u.get("suggestion"));
        }
        assertThat(byEvent.get(viaLocal)).containsEntry("profileId", "unknown-7").containsEntry("name", null)
                .containsEntry("targetEventId", null);   // bob 의 감지 행도 가리키지 않는다
        assertThat(byEvent.get(viaForeignId)).containsEntry("name", null)   // 엣지가 보낸 문자열 이상은 아무것도 안 나감
                .containsEntry("targetEventId", null);
    }

    @Test
    void unclaimedCameraDataIsVisibleToNobody() {
        String orphan = seed("cam-unclaimed-" + UUID.randomUUID(), "unknown-4");   // 출고 전 카메라에서 온 감지

        assertThat(eventIds(unknowns(alice))).doesNotContain(orphan);
        assertThat(eventIds(unknowns(bob))).doesNotContain(orphan);
        assertThat(post(alice, "/api/profiles", Map.of("name", "x", "unknownEventIds", List.of(orphan)))
                .getStatusCode().value()).isEqualTo(404);
    }

    @Test
    void adminCannotReachFaceData() {
        String admin = login("admin", ADMIN_PASSWORD);
        for (String uri : List.of("/api/unknowns", "/api/profiles")) {
            int status = http.get().uri(uri).header(HttpHeaders.AUTHORIZATION, "Bearer " + admin)
                    .retrieve().toBodilessEntity().getStatusCode().value();
            assertThat(status).as(uri).isEqualTo(403);
        }
    }

    // ---------------------------------------------------------------- helpers

    private String newUser() {
        String name = "u" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        assertThat(http.post().uri("/api/auth/signup").contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("username", name, "password", PASSWORD, "privacyConsent", true))
                .retrieve().toBodilessEntity().getStatusCode().value()).isEqualTo(201);
        return name;
    }

    private String login(String username, String password) {
        ResponseEntity<Map> res = http.post().uri("/api/auth/login").contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("username", username, "password", password)).retrieve().toEntity(Map.class);
        assertThat(res.getStatusCode().value()).as("login " + username).isEqualTo(200);
        return (String) res.getBody().get("access_token");
    }

    /** 출고 + claim 이 남기는 상태 (API 자체는 CameraTests 가 검증). */
    private void own(String username, String cameraId) {
        jdbc.sql("""
                        insert into cameras (camera_id, secret_hash, owner_id, claimed_at)
                        values (:camera, '{noop}unused', (select id from users where username = :user), now())
                        """)
                .param("camera", cameraId).param("user", username).update();
    }

    /** 4a 수신 경로가 남기는 unknowns 행 (스냅샷 없음, 임베딩 512-d). */
    private String seed(String cameraId, String localId) {
        String eventId = "test-" + UUID.randomUUID();
        float[] embedding = new float[512];
        embedding[0] = 1f;
        unknownStore.insertIfAbsent(new UnknownDetection(eventId, cameraId, localId, Instant.now(), embedding, -1f, null));
        return eventId;
    }

    /** 엣지가 비교 후보(bestProfileId)를 함께 보낸 감지. */
    private String seedSuggesting(String cameraId, String localId, String bestProfileId) {
        String eventId = "test-" + UUID.randomUUID();
        float[] embedding = new float[512];
        embedding[0] = 1f;
        unknownStore.insertIfAbsent(new UnknownDetection(eventId, cameraId, localId, Instant.now(), embedding,
                0.6f, bestProfileId));
        return eventId;
    }

    private String register(String token, String name, String unknownEventId) {
        ResponseEntity<Map> res = post(token, "/api/profiles", Map.of("name", name, "unknownEventIds", List.of(unknownEventId)));
        assertThat(res.getStatusCode().value()).as("register: %s", res.getBody()).isEqualTo(201);
        return (String) res.getBody().get("profileId");
    }

    /** 상태 코드만. body null 이면 본문 없이(PUT 이면 Content-Type 만 JSON). */
    private int call(String token, HttpMethod method, String uri, Map<String, Object> body) {
        var spec = http.method(method).uri(uri).header(HttpHeaders.AUTHORIZATION, "Bearer " + token);
        if (body != null) {
            spec = spec.contentType(MediaType.APPLICATION_JSON).body(body);
        } else if (method == HttpMethod.PUT) {
            spec = spec.contentType(MediaType.APPLICATION_JSON);
        }
        return spec.retrieve().toBodilessEntity().getStatusCode().value();
    }

    private ResponseEntity<Map> post(String token, String uri, Map<String, Object> body) {
        return http.post().uri(uri).header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                .contentType(MediaType.APPLICATION_JSON).body(body).retrieve().toEntity(Map.class);
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> unknowns(String token) {
        ResponseEntity<List> res = http.get().uri("/api/unknowns?limit=200").header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                .retrieve().toEntity(List.class);
        assertThat(res.getStatusCode().value()).isEqualTo(200);
        return res.getBody();
    }

    @SuppressWarnings("unchecked")
    private List<String> profileIds(String token) {
        ResponseEntity<List> res = http.get().uri("/api/profiles").header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                .retrieve().toEntity(List.class);
        assertThat(res.getStatusCode().value()).isEqualTo(200);
        return ((List<Map<String, Object>>) res.getBody()).stream().map(p -> (String) p.get("profileId")).toList();
    }

    private static List<Object> eventIds(List<Map<String, Object>> unknowns) {
        return unknowns.stream().map(u -> u.get("eventId")).toList();
    }
}
