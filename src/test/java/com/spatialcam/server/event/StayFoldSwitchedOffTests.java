package com.spatialcam.server.event;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.UUID;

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
import com.spatialcam.server.unknown.UnknownDetection;
import com.spatialcam.server.unknown.UnknownStore;

/**
 * 체류 카드 합치기의 스위치(spatialcam.feed.fold-stays=false): 이 기능 이전과 같다 — STARTED·ENDED 카드 두 장, 안 읽음 2, ENDED 는
 * stayStart·arrivedVia 를 싣지 않고 STARTED 는 foldedInto 가 없으며 SSE 접기 관계도 SETTLED 것만. SETTLED → STARTED 접기는 그대로.
 * 사람별 목록도 같다. 문장은 이전과 뜻이 같고 타입만 맞춘 null 열 2개(stay_start_id·stay_start_time)가 더 붙는다.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.grpc.server.port=0",
        "spatialcam.auth.admin-password=stay-fold-off-admin",
        "spatialcam.auth.jwt-secret=dGVzdC1qd3Qtc2VjcmV0LTAxMjM0NTY3ODlhYmNkZWY=",
        "spatialcam.feed.fold-stays=false"
})
@Import(TestcontainersConfiguration.class)
class StayFoldSwitchedOffTests {

    static final String PASSWORD = "quiet-stay-river";
    static final int LOITERING = EventType.EVENT_TYPE_LOITERING.getNumber();
    static final int TRANSIT = EventType.EVENT_TYPE_TRANSIT.getNumber();

    @Value("${local.server.port}")
    int port;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    EventStore events;

    @Autowired
    EventFeedStore feedStore;

    @Autowired
    UnknownStore unknowns;

    @Test
    @SuppressWarnings("unchecked")
    void switchedOffTheFeedIsAsItWasBefore() {
        RestClient http = RestClient.builder().baseUrl("http://localhost:" + port)
                .defaultStatusHandler(HttpStatusCode::isError, (req, res) -> { }).build();
        String name = "u" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        assertThat(http.post().uri("/api/auth/signup").contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("username", name, "password", PASSWORD, "privacyConsent", true))
                .retrieve().toBodilessEntity().getStatusCode().value()).isEqualTo(201);
        String token = (String) http.post().uri("/api/auth/login").contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("username", name, "password", PASSWORD)).retrieve().toEntity(Map.class).getBody()
                .get("access_token");
        String camera = "cam-stay-off-" + UUID.randomUUID();
        jdbc.sql("""
                        insert into cameras (camera_id, secret_hash, owner_id, claimed_at)
                        values (:camera, '{noop}unused', (select id from users where username = :user), now())
                        """).param("camera", camera).param("user", name).update();
        Instant base = Instant.now().minusSeconds(600).truncatedTo(ChronoUnit.MILLIS);
        String process = camera + "-" + base.toEpochMilli();
        String settled = save(camera, process + "-0", TRANSIT, base, base.plusMillis(4000),
                "{\"end\":\"TRANSIT_END_SETTLED\"}");
        String started = save(camera, process + "-1", LOITERING, base.plusMillis(700), base.plusMillis(6000),
                "{\"phase\":\"LOITERING_PHASE_STARTED\",\"episode_id\":\"ep-1\"}");
        String ended = save(camera, process + "-2", LOITERING, base.plusSeconds(60), null,
                "{\"phase\":\"LOITERING_PHASE_ENDED\",\"episode_id\":\"ep-1\"}");

        ResponseEntity<List> res = http.get().uri("/api/events").header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                .retrieve().toEntity(List.class);
        assertThat(res.getStatusCode().value()).as("feed %s", res.getBody()).isEqualTo(200);
        List<Map<String, Object>> feed = res.getBody();
        assertThat(feed.stream().map(e -> e.get("eventId")).toList()).containsExactly(ended, started);
        assertThat(feed.get(0)).containsEntry("stayStart", null).containsEntry("arrivedVia", null)
                .containsEntry("foldedInto", null);
        assertThat(feed.get(1).get("arrivedVia")).isEqualTo(Map.of("eventId", settled, "occurredAt", base.toString()));
        assertThat(((Number) http.get().uri("/api/events/unread-count").header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                .retrieve().toEntity(Map.class).getBody().get("count")).longValue()).isEqualTo(2);

        Map<String, Object> one = http.get().uri("/api/events/{id}", started)
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + token).retrieve().toEntity(Map.class).getBody();
        assertThat(one).containsEntry("eventId", started).containsEntry("foldedInto", null).containsEntry("stayStart", null);

        assertThat(feedStore.foldsOf(camera, ended)).isEqualTo(EventFeedStore.Folds.NONE);
        assertThat(feedStore.foldsOf(camera, started)).isEqualTo(new EventFeedStore.Folds(List.of(settled), null));
        assertThat(feedStore.stayEndOf(camera, started)).isEmpty();

        // 사람별 목록(검토 N4)도 이전과 같다 — 셋 다 그 사람: STARTED·ENDED 두 장, SETTLED 는 STARTED 로 접힌다
        String detection = "test-" + UUID.randomUUID();
        float[] embedding = new float[512];
        embedding[0] = 1f;
        unknowns.insertIfAbsent(new UnknownDetection(detection, camera, "unknown-70", base.minusSeconds(100), embedding,
                -1f, null));
        ResponseEntity<Map> registered = http.post().uri("/api/profiles")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + token).contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("name", "엄마", "unknownEventIds", List.of(detection))).retrieve().toEntity(Map.class);
        assertThat(registered.getStatusCode().value()).as("register %s", registered.getBody()).isEqualTo(201);
        ResponseEntity<List> person = http.get().uri("/api/events?profileId=" + registered.getBody().get("profileId"))
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + token).retrieve().toEntity(List.class);
        assertThat(person.getStatusCode().value()).as("person %s", person.getBody()).isEqualTo(200);
        List<Map<String, Object>> personList = person.getBody();
        assertThat(personList.stream().map(e -> e.get("eventId")).toList()).containsExactly(ended, started);
        assertThat(personList.get(0)).containsEntry("stayStart", null).containsEntry("arrivedVia", null);
        assertThat(personList.get(1).get("arrivedVia")).isEqualTo(Map.of("eventId", settled, "occurredAt", base.toString()));
    }

    private String save(String camera, String id, int type, Instant at, Instant judged, String payload) {
        assertThat(events.saveIfAbsent(new EventRecord(id, camera, type, 4, 0, null, null, null, null, "unknown-70",
                false, payload, at, new byte[] {1}, List.of(), List.of(), judged == null ? null : judged.toEpochMilli())))
                .isTrue();
        return id;
    }
}
