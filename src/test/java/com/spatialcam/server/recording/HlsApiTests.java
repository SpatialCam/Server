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
 * 같은 출처 HLS(재생 목록 + 조각 프록시): 소유자 격리, 체류 창 밖 조각 거부, Range(206·416), 응답 형식. 실제 Postgres·S3.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.grpc.server.port=0",
        "spatialcam.auth.admin-password=hls-test-admin",
        "spatialcam.auth.jwt-secret=dGVzdC1qd3Qtc2VjcmV0LTAxMjM0NTY3ODlhYmNkZWY="
})
@Import({TestcontainersConfiguration.class, com.spatialcam.server.S3TestcontainersConfiguration.class})
@SuppressWarnings("unchecked")
class HlsApiTests {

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
    com.spatialcam.server.storage.ObjectStorage storage;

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
    void ownerGetsThePlaylistAndRangedSegmentsOthersGet404() {
        long t = base.toEpochMilli();
        String ep = process + "-ep1";
        String started = save(process + "-0", LOITERING, 3, Instant.ofEpochMilli(t + 8_000), null,
                "{\"episode_id\":\"" + ep + "\",\"episode_start_wall_ms\":\"" + (t + 15_000) + "\"}");
        save(process + "-1", LOITERING, 3, Instant.ofEpochMilli(t + 26_000), null,
                "{\"phase\":\"LOITERING_PHASE_ENDED\",\"episode_id\":\"" + ep + "\"}");
        String fall = save(process + "-2", FALL, 4, Instant.ofEpochMilli(t + 30_000), null, null);
        String run = process + "-r1";
        byte[] video = new byte[1000];
        for (int i = 0; i < video.length; i++) {
            video[i] = (byte) i;
        }
        segment(camera, run, 0, t, t + 10_000, 1, List.of());   // 창(15−3−1 = 11 s) 밖 — 같은 카메라라도 열리지 않아야 한다
        segment(camera, run, 1, t + 10_000, t + 20_000, 1, List.of(ep));
        segment(camera, run, 2, t + 20_000, t + 30_000, 2, List.of(ep));
        for (int i = 0; i < 3; i++) {
            storage.put("segments/" + camera + "/" + run + "/" + i + ".ts", video, "video/mp2t");
        }
        String base = "/api/events/" + started + "/hls/";

        ResponseEntity<String> playlist = get(alice, base + "index.m3u8", null, String.class);
        assertThat(playlist.getStatusCode().value()).isEqualTo(200);
        assertThat(playlist.getHeaders().getContentType().toString()).isEqualTo("application/vnd.apple.mpegurl");
        assertThat(playlist.getHeaders().getCacheControl()).contains("no-store");
        assertThat(playlist.getBody()).contains("seg/" + run + "/1.ts", "seg/" + run + "/2.ts", "#EXT-X-ENDLIST",
                "#EXT-X-START:TIME-OFFSET=2.000").doesNotContain("/0.ts");

        ResponseEntity<byte[]> whole = get(alice, base + "seg/" + run + "/1.ts", null, byte[].class);
        assertThat(whole.getStatusCode().value()).isEqualTo(200);
        assertThat(whole.getBody()).isEqualTo(video);
        assertThat(whole.getHeaders().getContentType().toString()).isEqualTo("video/mp2t");
        assertThat(whole.getHeaders().getFirst("Accept-Ranges")).isEqualTo("bytes");
        assertThat(whole.getHeaders().getCacheControl()).isEqualTo("no-store");

        ResponseEntity<Void> head = http.head().uri(java.net.URI.create("http://localhost:" + port + base + "seg/" + run + "/1.ts"))
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + alice).retrieve().toBodilessEntity();
        assertThat(head.getStatusCode().value()).isEqualTo(200);
        assertThat(head.getHeaders().getContentLength()).isEqualTo(1000);

        ResponseEntity<byte[]> part = get(alice, base + "seg/" + run + "/1.ts", "bytes=10-19", byte[].class);
        assertThat(part.getStatusCode().value()).isEqualTo(206);
        assertThat(part.getHeaders().getFirst("Content-Range")).isEqualTo("bytes 10-19/1000");
        assertThat(part.getBody()).containsExactly(10, 11, 12, 13, 14, 15, 16, 17, 18, 19);

        ResponseEntity<byte[]> beyond = get(alice, base + "seg/" + run + "/1.ts", "bytes=5000-", byte[].class);
        assertThat(beyond.getStatusCode().value()).isEqualTo(416);
        assertThat(beyond.getHeaders().getFirst("Content-Range")).isEqualTo("bytes */1000");

        // 창 밖 조각·틀린 확장자·없는 조각·조각 없는 이벤트·남의 사용자 → 모두 404
        assertThat(get(alice, base + "seg/" + run + "/0.ts", null, byte[].class).getStatusCode().value()).isEqualTo(404);
        assertThat(get(alice, base + "seg/" + run + "/1.m4s", null, byte[].class).getStatusCode().value()).isEqualTo(404);
        assertThat(get(alice, base + "seg/" + run + "/9.ts", null, byte[].class).getStatusCode().value()).isEqualTo(404);
        assertThat(get(alice, "/api/events/" + fall + "/hls/index.m3u8", null, String.class).getStatusCode().value())
                .isEqualTo(404);
        String mallory = otherUser();
        assertThat(get(mallory, base + "index.m3u8", null, String.class).getStatusCode().value()).isEqualTo(404);
        assertThat(get(mallory, base + "seg/" + run + "/1.ts", null, byte[].class).getStatusCode().value()).isEqualTo(404);
        assertThat(get(null, base + "index.m3u8", null, String.class).getStatusCode().value()).isEqualTo(401);
    }

    /**
     * fMP4(엣지 형식: 한 파일 = init(ftyp+moov) + 본문(styp+moof+mdat)): 재생 목록의 EXT-X-MAP·EXT-X-BYTERANGE 가 가리키는
     * 두 구간을 프록시가 Range 로 정확히 나눠 준다. hls.js 는 init 을 "bytes=0-(init−1)", 본문을 끝을 적은 구간으로 받는다.
     */
    @Test
    void fmp4InitAndBodyComeAsByteRangesOfOneObject() {
        long t = base.toEpochMilli();
        String ep = process + "-ep1";
        String started = save(process + "-0", LOITERING, 3, Instant.ofEpochMilli(t + 8_000), null,
                "{\"episode_id\":\"" + ep + "\",\"episode_start_wall_ms\":\"" + (t + 15_000) + "\"}");
        save(process + "-1", LOITERING, 3, Instant.ofEpochMilli(t + 26_000), null,
                "{\"phase\":\"LOITERING_PHASE_ENDED\",\"episode_id\":\"" + ep + "\"}");
        String run = process + "-r1";
        int init = 40;
        byte[] file = new byte[1000];
        for (int i = 0; i < file.length; i++) {
            file[i] = (byte) (i * 7);
        }
        segment(camera, run, 1, t + 10_000, t + 20_000, 1, List.of(ep), "video/mp4", init);
        segment(camera, run, 2, t + 20_000, t + 30_000, 2, List.of(ep), "video/mp4", init);
        for (int i = 1; i <= 2; i++) {
            storage.put("segments/" + camera + "/" + run + "/" + i + ".m4s", file, "video/mp4");
        }
        String base = "/api/events/" + started + "/hls/";

        ResponseEntity<String> playlist = get(alice, base + "index.m3u8", null, String.class);
        assertThat(playlist.getStatusCode().value()).isEqualTo(200);
        assertThat(playlist.getBody())
                .contains("#EXT-X-MAP:URI=\"seg/" + run + "/1.m4s\",BYTERANGE=\"40@0\"\n",
                        "#EXT-X-BYTERANGE:960@40\nseg/" + run + "/1.m4s\n", "#EXT-X-BYTERANGE:960@40\nseg/" + run + "/2.m4s\n",
                        "#EXT-X-ENDLIST")
                .doesNotContain(".ts");

        ResponseEntity<byte[]> whole = get(alice, base + "seg/" + run + "/1.m4s", null, byte[].class);
        assertThat(whole.getStatusCode().value()).isEqualTo(200);
        assertThat(whole.getHeaders().getContentType().toString()).isEqualTo("video/mp4");
        assertThat(whole.getBody()).isEqualTo(file);

        ResponseEntity<byte[]> initPart = get(alice, base + "seg/" + run + "/1.m4s", "bytes=0-39", byte[].class);
        assertThat(initPart.getStatusCode().value()).isEqualTo(206);
        assertThat(initPart.getHeaders().getFirst("Content-Range")).isEqualTo("bytes 0-39/1000");
        assertThat(initPart.getHeaders().getContentType().toString()).isEqualTo("video/mp4");
        assertThat(initPart.getBody()).isEqualTo(java.util.Arrays.copyOfRange(file, 0, init));

        ResponseEntity<byte[]> body = get(alice, base + "seg/" + run + "/2.m4s", "bytes=40-999", byte[].class);
        assertThat(body.getStatusCode().value()).isEqualTo(206);
        assertThat(body.getHeaders().getFirst("Content-Range")).isEqualTo("bytes 40-999/1000");
        assertThat(body.getBody()).isEqualTo(java.util.Arrays.copyOfRange(file, init, file.length));

        ResponseEntity<byte[]> open = get(alice, base + "seg/" + run + "/2.m4s", "bytes=40-", byte[].class);
        assertThat(open.getStatusCode().value()).isEqualTo(206);
        assertThat(open.getHeaders().getFirst("Content-Range")).isEqualTo("bytes 40-999/1000");

        ResponseEntity<byte[]> beyond = get(alice, base + "seg/" + run + "/1.m4s", "bytes=1000-", byte[].class);
        assertThat(beyond.getStatusCode().value()).isEqualTo(416);
        assertThat(beyond.getHeaders().getFirst("Content-Range")).isEqualTo("bytes */1000");

        // fMP4 조각을 .ts 로 부르면 404(확장자는 행의 content_type 으로 정해진다)
        assertThat(get(alice, base + "seg/" + run + "/1.ts", null, byte[].class).getStatusCode().value()).isEqualTo(404);
    }

    private <T> ResponseEntity<T> get(String token, String path, String range, Class<T> type) {
        var req = http.get().uri(java.net.URI.create("http://localhost:" + port + path));
        if (token != null) {
            req = req.header(HttpHeaders.AUTHORIZATION, "Bearer " + token);
        }
        if (range != null) {
            req = req.header(HttpHeaders.RANGE, range);
        }
        return req.retrieve().toEntity(type);
    }

    private String otherUser() {
        String name = "u" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        http.post().uri("/api/auth/signup").contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("username", name, "password", PASSWORD, "privacyConsent", true)).retrieve().toBodilessEntity();
        return (String) http.post().uri("/api/auth/login").contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("username", name, "password", PASSWORD)).retrieve().toEntity(Map.class).getBody()
                .get("access_token");
    }

    private void segment(String cam, String run, int index, long start, long end, int segmentEnd, List<String> episodes) {
        segment(cam, run, index, start, end, segmentEnd, episodes, "video/mp2t", 0);
    }

    private void segment(String cam, String run, int index, long start, long end, int segmentEnd, List<String> episodes,
            String contentType, int initSize) {
        String ext = "video/mp4".equals(contentType) ? ".m4s" : ".ts";
        jdbc.sql("""
                        insert into recording_segments (camera_id, run_id, segment_index, start_wall_ms, end_wall_ms,
                                                        segment_end, content_type, init_size, total_bytes, object_key)
                        values (?, ?, ?, ?, ?, ?, ?, ?, 1000, ?)
                        """).params(cam, run, index, start, end, segmentEnd, contentType, initSize,
                        "segments/" + cam + "/" + run + "/" + index + ext)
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
