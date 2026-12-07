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

    @Autowired
    com.spatialcam.server.clip.ClipStore clips;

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

        // 끝난 체류의 STARTED 는 목록에서 ENDED 로 접혀 있다(체류 카드 합치기 12-07) — 단건 조회로 연다. 값은 그대로
        assertThat(feed("")).extracting(e -> e.get("eventId")).contains(ended, fall).doesNotContain(started);
        Map<String, Object> rec = (Map<String, Object>) one(started).get("recording");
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

    /**
     * 12-05 사용자 결정: "자리 떠남"(ENDED) 카드는 자기 클립이 없으므로, recording.posterUrl = 같은 체류 STARTED 의 클립 대표 프레임
     * (clip.keyframeUrl 과 같은 시간 제한 링크). STARTED·ENDED 가 같은 값. STARTED 에 대표 프레임이 없거나, 클립 행의 카메라가 다르거나,
     * 같은 episode_id 를 다른 계정의 카메라가 쓰면 null — 남의 사진이 붙지 않는다.
     */
    @Test
    void endedStayGetsItsStartedFrameAsPosterAndNeverAnotherAccounts() {
        long t = base.toEpochMilli();
        String ep = process + "-ep1";
        String started = save(process + "-0", LOITERING, 3, Instant.ofEpochMilli(t + 8_000), null,
                "{\"phase\":\"LOITERING_PHASE_STARTED\",\"episode_id\":\"" + ep + "\",\"episode_start_wall_ms\":\"" + (t + 5_000) + "\"}");
        String ended = save(process + "-1", LOITERING, 3, Instant.ofEpochMilli(t + 26_000), null,
                "{\"phase\":\"LOITERING_PHASE_ENDED\",\"episode_id\":\"" + ep + "\",\"episode_start_wall_ms\":\"" + (t + 5_000) + "\"}");
        clip(started, camera, "keyframes/" + started + ".jpg", Instant.ofEpochMilli(t + 8_000));
        segment(camera, process + "-r1", 0, t, t + 30_000, 2, List.of(ep));

        // 대표 프레임 없는 STARTED 클립
        String ep2 = process + "-ep2";
        String bareStarted = save(process + "-2", LOITERING, 5, Instant.ofEpochMilli(t + 38_000), null,
                "{\"episode_id\":\"" + ep2 + "\",\"episode_start_wall_ms\":\"" + (t + 35_000) + "\"}");
        clip(bareStarted, camera, null, Instant.ofEpochMilli(t + 38_000));
        segment(camera, process + "-r2", 0, t + 30_000, t + 60_000, 2, List.of(ep2));

        // 클립 행의 카메라가 이벤트 카메라와 다름(다른 기기가 같은 event_id 로 올린 클립) — 쓰지 않는다
        String ep3 = process + "-ep3";
        String foreignClipped = save(process + "-3", LOITERING, 6, Instant.ofEpochMilli(t + 68_000), null,
                "{\"episode_id\":\"" + ep3 + "\",\"episode_start_wall_ms\":\"" + (t + 65_000) + "\"}");
        clip(foreignClipped, "cam-intruder-" + UUID.randomUUID(), "keyframes/intruder.jpg", Instant.ofEpochMilli(t + 68_000));
        segment(camera, process + "-r3", 0, t + 60_000, t + 90_000, 2, List.of(ep3));

        // 다른 계정(bob)의 카메라가 같은 episode_id 문자열(ep4)을 쓰고 STARTED 대표 프레임이 있다. alice 의 ep4 는 ENDED 만 있다
        String ep4 = process + "-ep4";
        String bobCamera = "cam-bob-" + UUID.randomUUID();
        jdbc.sql("insert into cameras (camera_id, secret_hash, owner_id, claimed_at) values (?, '{noop}unused', (select id from users where username = ?), now())")
                .params(bobCamera, otherUserName()).update();
        String bobStarted = saveOn(bobCamera, bobCamera + "-1-0", Instant.ofEpochMilli(t + 98_000),
                "{\"episode_id\":\"" + ep4 + "\",\"episode_start_wall_ms\":\"" + (t + 95_000) + "\"}");
        clip(bobStarted, bobCamera, "keyframes/" + bobStarted + ".jpg", Instant.ofEpochMilli(t + 98_000));
        segment(bobCamera, bobCamera + "-1-r1", 0, t + 90_000, t + 120_000, 2, List.of(ep4));
        String aliceEnded = save(process + "-4", LOITERING, 7, Instant.ofEpochMilli(t + 110_000), null,
                "{\"phase\":\"LOITERING_PHASE_ENDED\",\"episode_id\":\"" + ep4 + "\",\"episode_start_wall_ms\":\"" + (t + 95_000) + "\"}");
        segment(camera, process + "-r4", 0, t + 90_000, t + 120_000, 2, List.of(ep4));

        // 끝난 체류의 STARTED 는 목록에서 접혀 있다(체류 카드 합치기 12-07) — 단건 조회로 연다
        Map<String, Object> startedRec = (Map<String, Object>) one(started).get("recording");
        Map<String, Object> endedRec = (Map<String, Object>) item(ended).get("recording");
        assertThat(item(ended)).containsEntry("clip", null);
        assertThat((String) endedRec.get("posterUrl")).contains("keyframes/" + started + ".jpg").contains("X-Amz-Signature");
        assertThat((String) startedRec.get("posterUrl")).contains("keyframes/" + started + ".jpg");
        // 단건 조회도 같은 모양
        assertThat((String) ((Map<String, Object>) one(ended).get("recording")).get("posterUrl"))
                .contains("keyframes/" + started + ".jpg");

        assertThat((Map<String, Object>) item(bareStarted).get("recording")).containsEntry("posterUrl", null);
        assertThat((Map<String, Object>) item(foreignClipped).get("recording")).containsEntry("posterUrl", null);
        Map<String, Object> aliceEndedRec = (Map<String, Object>) item(aliceEnded).get("recording");
        assertThat(aliceEndedRec).isNotNull().containsEntry("posterUrl", null);
        assertThat(feed("").toString()).doesNotContain(bobStarted);
    }

    /** 같은 계정의 카메라 2대가 같은 episode_id 문자열을 쓰고 각자 대표 프레임이 있으면, 각자 자기 것(카메라별 묶음 — forEvents). */
    @Test
    void twoCamerasOfOneOwnerSharingAnEpisodeIdKeepTheirOwnPosters() {
        long t = base.toEpochMilli();
        String ep = "ep-shared-" + UUID.randomUUID();
        String camera2 = "cam-fold2-" + UUID.randomUUID();
        jdbc.sql("insert into cameras (camera_id, secret_hash, owner_id, claimed_at) select ?, '{noop}unused', owner_id, now() from cameras where camera_id = ?")
                .params(camera2, camera).update();
        String one = saveOn(camera, process + "-0", Instant.ofEpochMilli(t + 8_000),
                "{\"episode_id\":\"" + ep + "\",\"episode_start_wall_ms\":\"" + (t + 5_000) + "\"}");
        String two = saveOn(camera2, camera2 + "-1-0", Instant.ofEpochMilli(t + 9_000),
                "{\"episode_id\":\"" + ep + "\",\"episode_start_wall_ms\":\"" + (t + 6_000) + "\"}");
        clip(one, camera, "keyframes/" + one + ".jpg", Instant.ofEpochMilli(t + 8_000));
        clip(two, camera2, "keyframes/" + two + ".jpg", Instant.ofEpochMilli(t + 9_000));
        segment(camera, process + "-r1", 0, t, t + 30_000, 2, List.of(ep));
        segment(camera2, camera2 + "-1-r1", 0, t, t + 30_000, 2, List.of(ep));

        List<Map<String, Object>> page = feed("");
        assertThat(poster(page, one)).contains("keyframes/" + one + ".jpg").doesNotContain(two);
        assertThat(poster(page, two)).contains("keyframes/" + two + ".jpg").doesNotContain(one);
    }

    /** 녹화 중(ENDED 없음, live)인 체류도 STARTED 의 대표 프레임을 포스터로 준다. */
    @Test
    void anOpenStayAlreadyHasItsPoster() {
        long t = System.currentTimeMillis() - 15_000;
        String ep = process + "-ep-live";
        String started = save(process + "-0", LOITERING, 3, Instant.ofEpochMilli(t + 2_000), null,
                "{\"episode_id\":\"" + ep + "\",\"episode_start_wall_ms\":\"" + t + "\"}");
        clip(started, camera, "keyframes/" + started + ".jpg", Instant.ofEpochMilli(t + 2_000));
        segment(camera, process + "-r1", 0, t - 2_000, t + 8_000, 1, List.of(ep));

        Map<String, Object> rec = (Map<String, Object>) item(started).get("recording");
        assertThat(rec).containsEntry("live", true);
        assertThat((String) rec.get("posterUrl")).contains("keyframes/" + started + ".jpg");
    }

    /** STARTED 가 둘이고 이른 쪽 클립에 대표 프레임이 없으면 늦은 쪽 것(distinct on 순서 × keyframe_key is not null). */
    @Test
    void theEarliestStartedWithAFrameIsThePoster() {
        long t = base.toEpochMilli();
        String ep = process + "-ep1";
        String early = save(process + "-0", LOITERING, 3, Instant.ofEpochMilli(t + 8_000), null,
                "{\"episode_id\":\"" + ep + "\",\"episode_start_wall_ms\":\"" + (t + 5_000) + "\"}");
        String late = save(process + "-1", LOITERING, 3, Instant.ofEpochMilli(t + 12_000), null,
                "{\"episode_id\":\"" + ep + "\",\"episode_start_wall_ms\":\"" + (t + 5_000) + "\"}");
        String ended = save(process + "-2", LOITERING, 3, Instant.ofEpochMilli(t + 26_000), null,
                "{\"phase\":\"LOITERING_PHASE_ENDED\",\"episode_id\":\"" + ep + "\"}");
        clip(early, camera, null, Instant.ofEpochMilli(t + 8_000));
        clip(late, camera, "keyframes/" + late + ".jpg", Instant.ofEpochMilli(t + 12_000));
        clip(ended, camera, "keyframes/" + ended + ".jpg", Instant.ofEpochMilli(t + 26_000));   // ENDED 자기 프레임은 쓰지 않는다
        segment(camera, process + "-r1", 0, t, t + 30_000, 2, List.of(ep));

        assertThat(poster(feed(""), ended)).contains("keyframes/" + late + ".jpg");
        // 끝난 체류의 STARTED 둘은 목록에서 접혀 있다(체류 카드 합치기 12-07) — 단건 조회로도 같은 포스터
        for (String id : List.of(early, late)) {
            assertThat(poster(List.of(one(id)), id)).as(id).contains("keyframes/" + late + ".jpg");
        }
    }

    private static String poster(List<Map<String, Object>> page, String eventId) {
        Map<String, Object> item = page.stream().filter(e -> eventId.equals(e.get("eventId"))).findFirst().orElseThrow();
        return (String) ((Map<String, Object>) item.get("recording")).get("posterUrl");
    }

    private String bobName;

    private String otherUserName() {
        if (bobName == null) {
            bobName = "u" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
            assertThat(http.post().uri("/api/auth/signup").contentType(MediaType.APPLICATION_JSON)
                    .body(Map.of("username", bobName, "password", PASSWORD, "privacyConsent", true))
                    .retrieve().toBodilessEntity().getStatusCode().value()).isEqualTo(201);
        }
        return bobName;
    }

    private String saveOn(String cam, String id, Instant at, String payload) {
        assertThat(events.saveIfAbsent(new EventRecord(id, cam, LOITERING, 1, 0, null, null, null, null, null,
                false, payload, at, new byte[] {1}, List.of(), List.of(), null))).isTrue();
        return id;
    }

    private void clip(String eventId, String cam, String keyframeKey, Instant at) {
        clips.upsert(new com.spatialcam.server.clip.ClipRecord(eventId, cam, "clips/" + eventId + ".mp4", "video/mp4", 1234,
                at.minusSeconds(3), at.plusSeconds(7), at, 640, 360, 15, false, keyframeKey));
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
