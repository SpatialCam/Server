package com.spatialcam.server.recording;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.Set;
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
import com.spatialcam.server.event.EventFeedStore;
import com.spatialcam.server.event.EventRecord;
import com.spatialcam.server.event.EventStore;
import com.spatialcam.server.search.SearchStore;

/**
 * 피드의 recording(체류 전체 영상 — 연속 녹화 조각, V21): LOITERING 항목에 {hls, live, inSec, outSec}. 창 계산의 세부는 PlaybackTests,
 * 여기서는 실제 Postgres 조회(체류 시각·적힌 run·카메라 격리)와 응답 모양.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.grpc.server.port=0",
        "spatialcam.auth.admin-password=rec-test-admin",
        "spatialcam.auth.jwt-secret=dGVzdC1qd3Qtc2VjcmV0LTAxMjM0NTY3ODlhYmNkZWY="
})
@Import(TestcontainersConfiguration.class)
@SuppressWarnings("unchecked")
class RecordingFeedTests {

    static final String PASSWORD = "quiet-fold-river";
    static final int LOITERING = EventType.EVENT_TYPE_LOITERING.getNumber();
    static final int TRANSIT = EventType.EVENT_TYPE_TRANSIT.getNumber();
    static final int FALL = EventType.EVENT_TYPE_FALL.getNumber();
    static final String SETTLED = "{\"end\":\"TRANSIT_END_SETTLED\"}";
    static final String STARTED = "{\"phase\":\"LOITERING_PHASE_STARTED\",\"episode_id\":\"ep-%s\"}";

    @Value("${local.server.port}")
    int port;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    EventStore events;

    @Autowired
    EventFeedStore feedStore;

    @Autowired
    SearchStore search;

    private RestClient http;
    private String alice;
    private String camera;
    private String process;
    private Instant base;

    @BeforeEach
    void setUp() {
        http = RestClient.builder().baseUrl("http://localhost:" + port)
                .defaultStatusHandler(HttpStatusCode::isError, (req, res) -> { }).build();
        String name = "u" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        assertThat(http.post().uri("/api/auth/signup").contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("username", name, "password", PASSWORD, "privacyConsent", true))
                .retrieve().toBodilessEntity().getStatusCode().value()).isEqualTo(201);
        alice = (String) http.post().uri("/api/auth/login").contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("username", name, "password", PASSWORD)).retrieve().toEntity(Map.class).getBody()
                .get("access_token");
        camera = "cam-fold-" + UUID.randomUUID();
        jdbc.sql("""
                        insert into cameras (camera_id, secret_hash, owner_id, claimed_at)
                        values (:camera, '{noop}unused', (select id from users where username = :user), now())
                        """).param("camera", camera).param("user", name).update();
        base = Instant.now().minusSeconds(600).truncatedTo(ChronoUnit.MILLIS);
        process = camera + "-" + base.toEpochMilli();
    }

    @Test
    void stayItemsCarryTheirRecordingAndOtherCamerasNeverMix() {
        long t = base.toEpochMilli();
        String ep = process + "-ep1";
        String started = save(process + "-0", LOITERING, 3, Instant.ofEpochMilli(t + 8_000), null,
                "{\"phase\":\"LOITERING_PHASE_STARTED\",\"episode_id\":\"" + ep + "\",\"episode_start_wall_ms\":\"" + (t + 5_000) + "\"}");
        String ended = save(process + "-1", LOITERING, 3, Instant.ofEpochMilli(t + 26_000), null,
                "{\"phase\":\"LOITERING_PHASE_ENDED\",\"episode_id\":\"" + ep + "\"}");
        String fall = save(process + "-2", FALL, 4, Instant.ofEpochMilli(t + 30_000), null, null);
        String run = process + "-r1";
        segment(camera, run, 0, t, t + 10_000, 1, List.of());              // 적히지 않은 앞 조각 — 창(시작 5−3−1 = 1 s)으로 들어온다
        segment(camera, run, 1, t + 10_000, t + 20_000, 1, List.of(ep));
        segment(camera, run, 2, t + 20_000, t + 30_000, 2, List.of(ep));   // RUN_END

        // 다른 카메라가 같은 episode_id 를 적은 조각 — 섞이면 안 된다
        String other = "cam-other-" + UUID.randomUUID();
        segment(other, other + "-1-r1", 0, t + 30_000, t + 90_000, 2, List.of(ep));

        Map<String, Object> rec = (Map<String, Object>) item(started).get("recording");
        assertThat(rec).containsEntry("hls", "/api/events/" + started + "/hls/index.m3u8").containsEntry("live", false);
        assertThat(((Number) rec.get("inSec")).doubleValue()).isEqualTo(2.0);   // 시작 5 − pre 3
        assertThat(((Number) rec.get("outSec")).doubleValue()).isEqualTo(28.0);   // ENDED 26 + post 2
        assertThat(((Map<String, Object>) item(ended).get("recording")).get("hls"))
                .isEqualTo("/api/events/" + ended + "/hls/index.m3u8");
        assertThat(item(fall)).containsEntry("recording", null);
    }

    /** 녹화 중(ENDED 없음, run 이 막 받은 조각): live, outSec null. 조각이 없는 체류는 recording null. */
    @Test
    void openStayIsLiveAndStaysWithoutSegmentsHaveNone() {
        long t = System.currentTimeMillis() - 15_000;
        String ep = process + "-ep2";
        String started = save(process + "-0", LOITERING, 3, Instant.ofEpochMilli(t + 2_000), null,
                "{\"episode_id\":\"" + ep + "\",\"episode_start_wall_ms\":\"" + t + "\"}");
        String bare = save(process + "-1", LOITERING, 5, Instant.ofEpochMilli(t + 3_000), null,
                "{\"episode_id\":\"" + process + "-ep3\"}");
        segment(camera, process + "-r1", 0, t - 2_000, t + 8_000, 1, List.of(ep));

        Map<String, Object> rec = (Map<String, Object>) item(started).get("recording");
        assertThat(rec).containsEntry("live", true).containsEntry("outSec", null);
        assertThat(item(bare)).containsEntry("recording", null);
    }

    private void segment(String cam, String run, int index, long start, long end, int segmentEnd, List<String> episodes) {
        jdbc.sql("""
                        insert into recording_segments (camera_id, run_id, segment_index, start_wall_ms, end_wall_ms,
                                                        segment_end, content_type, total_bytes, object_key)
                        values (?, ?, ?, ?, ?, ?, 'video/mp2t', 1000, ?)
                        """).params(cam, run, index, start, end, segmentEnd, "segments/" + cam + "/" + run + "/" + index + ".ts")
                .update();
        for (String ep : episodes) {
            jdbc.sql("insert into segment_episodes (camera_id, episode_id, run_id, segment_index) values (?, ?, ?, ?)")
                    .params(cam, ep, run, index).update();
        }
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> item(String eventId) {
        return feed("").stream().filter(e -> eventId.equals(e.get("eventId"))).findFirst().orElseThrow();
    }

    private String save(String id, int type, int track, Instant at, Instant judged, String payload) {
        assertThat(events.saveIfAbsent(new EventRecord(id, camera, type, track, 0, null, null, null, null, null,
                false, payload, at, new byte[] {1}, List.of(), List.of(), judged == null ? null : judged.toEpochMilli())))
                .isTrue();
        return id;
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> feed(String query) {
        ResponseEntity<List> res = http.get().uri("/api/events" + query)
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + alice).retrieve().toEntity(List.class);
        assertThat(res.getStatusCode().value()).as("feed %s", res.getBody()).isEqualTo(200);
        return res.getBody();
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> one(String eventId) {
        ResponseEntity<Map> res = http.get().uri("/api/events/" + eventId)
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + alice).retrieve().toEntity(Map.class);
        assertThat(res.getStatusCode().value()).as("event %s", res.getBody()).isEqualTo(200);
        return res.getBody();
    }

    private long unreadCount() {
        return ((Number) http.get().uri("/api/events/unread-count").header(HttpHeaders.AUTHORIZATION, "Bearer " + alice)
                .retrieve().toEntity(Map.class).getBody().get("count")).longValue();
    }

    private static List<Object> ids(List<Map<String, Object>> feed) {
        return feed.stream().map(e -> e.get("eventId")).toList();
    }
}
