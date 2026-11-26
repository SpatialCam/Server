package com.spatialcam.server.event;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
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

import com.spatialcam.edge.event.v1.EventType;
import com.spatialcam.server.TestcontainersConfiguration;
import com.spatialcam.server.clip.ClipRecord;
import com.spatialcam.server.clip.ClipStore;
import com.spatialcam.server.unknown.UnknownDetection;
import com.spatialcam.server.unknown.UnknownStore;

/**
 * 이벤트 피드 통합 테스트: 실제 Tomcat + Postgres. 이벤트·클립·후보는 수신 경로의 저장 포트로 직접 넣는다
 * (gRPC 전송 자체는 EdgeEventGrpcServiceTests·ClipUploadTests 가 검증). 링크는 presigned URL 문자열만 본다 —
 * 서명은 로컬 계산이라 스토리지 컨테이너가 없어도 만들어진다(실제 다운로드는 ProfileApiTests 가 검증한 같은 경로).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.grpc.server.port=0",
        "spatialcam.auth.admin-password=" + EventFeedTests.ADMIN_PASSWORD,
        "spatialcam.auth.jwt-secret=dGVzdC1qd3Qtc2VjcmV0LTAxMjM0NTY3ODlhYmNkZWY="
})
@Import(TestcontainersConfiguration.class)
class EventFeedTests {

    static final String ADMIN_PASSWORD = "feed-test-admin";
    static final String PASSWORD = "quiet-feed-river";
    static final int FALL = EventType.EVENT_TYPE_FALL.getNumber();

    @Value("${local.server.port}")
    int port;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    EventStore events;

    @Autowired
    ClipStore clips;

    @Autowired
    UnknownStore unknowns;

    private RestClient http;
    private String alice;
    private String bob;
    private String cameraA;
    private String cameraB;
    /** 이벤트 시각의 기준 (밀리초로 자름 — 응답의 ISO 시각과 정확히 비교하려고). 카메라가 테스트마다 새것이라 섞이지 않는다. */
    private Instant base;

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
        base = Instant.now().truncatedTo(ChronoUnit.MILLIS);
    }

    @Test
    void feedShowsOnlyMyCamerasNewestFirst() {
        String a1 = event(cameraA, FALL, base.minusSeconds(3), "넘어짐", null);
        String b1 = event(cameraB, FALL, base.minusSeconds(2), "넘어짐", null);
        String a2 = event(cameraA, FALL, base.minusSeconds(1), "다시 넘어짐", null);

        assertThat(ids(feed(alice, ""))).containsExactly(a2, a1);
        assertThat(ids(feed(bob, ""))).containsExactly(b1);
    }

    @Test
    void itemCarriesTypeDescriptionAndTime() {
        String id = event(cameraA, FALL, base, "거실에서 사람이 넘어짐", "unknown-1");
        String unknownType = event(cameraA, 99, base.minusSeconds(1), null, null);   // 엣지가 먼저 추가한 종류

        List<Map<String, Object>> feed = feed(alice, "");
        Map<String, Object> fall = feed.get(0);
        assertThat(fall).containsEntry("eventId", id).containsEntry("cameraId", cameraA)
                .containsEntry("type", "FALL").containsEntry("typeCode", FALL)
                .containsEntry("description", "거실에서 사람이 넘어짐").containsEntry("localId", "unknown-1");
        assertThat(Instant.parse((String) fall.get("occurredAt"))).isEqualTo(base);
        assertThat(feed.get(1)).containsEntry("eventId", unknownType)
                .containsEntry("type", "UNRECOGNIZED").containsEntry("typeCode", 99);
    }

    @Test
    void localIdResolvesToNameOnceRegistered() {
        // 엣지 로컬 id unknown-3 으로 찍힌 이벤트 — 아직 이름 없음
        String fall = event(cameraA, FALL, base, "넘어짐", "unknown-3");
        assertThat(feed(alice, "").get(0)).containsEntry("eventId", fall).containsEntry("personName", null);

        // 같은 로컬 id 의 후보를 "엄마" 로 등록하면, 등록 전에 찍힌 이벤트도 이름으로 보인다
        String candidate = "test-" + UUID.randomUUID();
        float[] embedding = new float[512];
        embedding[0] = 1f;
        unknowns.insertIfAbsent(new UnknownDetection(candidate, cameraA, "unknown-3", base.minusSeconds(10),
                embedding, -1f, null));
        ResponseEntity<Map> registered = http.post().uri("/api/profiles")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + alice).contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("name", "엄마", "unknownEventIds", List.of(candidate))).retrieve().toEntity(Map.class);
        assertThat(registered.getStatusCode().value()).isEqualTo(201);

        assertThat(feed(alice, "").get(0)).containsEntry("eventId", fall).containsEntry("personName", "엄마");

        // 프로필을 지우면 이름도 사라진다 (tombstone)
        http.delete().uri("/api/profiles/" + registered.getBody().get("profileId"))
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + alice).retrieve().toBodilessEntity();
        assertThat(feed(alice, "").get(0)).containsEntry("personName", null);
    }

    @Test
    @SuppressWarnings("unchecked")
    void clipLinksAppearOnceTheClipArrives() {
        String withClip = event(cameraA, FALL, base, "넘어짐", null);
        String withoutClip = event(cameraA, FALL, base.minusSeconds(1), "넘어짐", null);
        clips.upsert(new ClipRecord(withClip, cameraA, "clips/" + withClip + ".mp4", "video/mp4", 1234,
                base.minusSeconds(5), base.plusSeconds(5), base, 1280, 720, 15, false,
                "keyframes/" + withClip + ".jpg"));

        List<Map<String, Object>> feed = feed(alice, "");
        Map<String, Object> clip = (Map<String, Object>) feed.get(0).get("clip");
        assertThat(feed.get(0)).containsEntry("eventId", withClip);
        assertThat((String) clip.get("url")).contains("clips/" + withClip + ".mp4").contains("X-Amz-Signature");
        assertThat((String) clip.get("keyframeUrl")).contains("keyframes/" + withClip + ".jpg");
        assertThat(clip).containsEntry("contentType", "video/mp4");
        assertThat(Instant.parse((String) clip.get("eventTime"))).isEqualTo(base);
        assertThat(feed.get(1)).containsEntry("eventId", withoutClip).containsEntry("clip", null);
    }

    @Test
    void pagingWithBefore() {
        String newest = event(cameraA, FALL, base, null, null);
        String middle = event(cameraA, FALL, base.minusSeconds(1), null, null);
        String oldest = event(cameraA, FALL, base.minusSeconds(2), null, null);

        List<Map<String, Object>> first = feed(alice, "?limit=2");
        assertThat(ids(first)).containsExactly(newest, middle);
        String cursor = (String) first.get(1).get("occurredAt");
        assertThat(ids(feed(alice, "?limit=2&before=" + cursor))).containsExactly(oldest);
    }

    @Test
    void feedIsForCameraOwnersOnly() {
        String admin = login("admin", ADMIN_PASSWORD);
        assertThat(http.get().uri("/api/events").header(HttpHeaders.AUTHORIZATION, "Bearer " + admin)
                .retrieve().toBodilessEntity().getStatusCode().value()).isEqualTo(403);
        assertThat(http.get().uri("/api/events").retrieve().toBodilessEntity().getStatusCode().value())
                .isEqualTo(401);
    }

    // ---------------------------------------------------------------- helpers

    private String event(String cameraId, int type, Instant at, String description, String localId) {
        String id = "test-" + UUID.randomUUID();
        assertThat(events.saveIfAbsent(new EventRecord(id, cameraId, type, 1, 0, null, description, localId,
                false, null, at, new byte[] {1}))).isTrue();
        return id;
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> feed(String token, String query) {
        ResponseEntity<List> res = http.get().uri("/api/events" + query)
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + token).retrieve().toEntity(List.class);
        assertThat(res.getStatusCode().value()).as("feed %s", res.getBody()).isEqualTo(200);
        return res.getBody();
    }

    private static List<Object> ids(List<Map<String, Object>> feed) {
        return feed.stream().map(e -> e.get("eventId")).toList();
    }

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

    private void own(String username, String cameraId) {
        jdbc.sql("""
                        insert into cameras (camera_id, secret_hash, owner_id, claimed_at)
                        values (:camera, '{noop}unused', (select id from users where username = :user), now())
                        """)
                .param("camera", cameraId).param("user", username).update();
    }
}
