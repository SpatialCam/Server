package com.spatialcam.server.event;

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
import com.spatialcam.server.search.SearchStore;

/**
 * 같은 도착 접기(12-04, {@link EventFolds}): Transit SETTLED 뒤 2.5 s 안의 같은 프로세스·같은 track 의 Loitering STARTED 가 있으면
 * 피드·안 읽음 수·페이지에서 SETTLED 가 빠지고 STARTED 가 arrivedVia 를 싣는다. 단건 조회는 SETTLED 도 열리고 foldedInto 를 싣는다.
 * 이벤트는 엣지 형식 id("&lt;camera&gt;-&lt;start_ms&gt;-&lt;seq&gt;")로 넣는다 — 프로세스 접두어가 조건이다.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.grpc.server.port=0",
        "spatialcam.auth.admin-password=fold-test-admin",
        "spatialcam.auth.jwt-secret=dGVzdC1qd3Qtc2VjcmV0LTAxMjM0NTY3ODlhYmNkZWY="
})
@Import(TestcontainersConfiguration.class)
class EventFoldTests {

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
    void settledFoldsIntoTheStartedOfTheSameArrival() {
        String older = save(process + "-0", FALL, 1, base.minusSeconds(30), null, null);
        String settled = save(process + "-1", TRANSIT, 4, base, base.plusMillis(4234), SETTLED);
        String started = save(process + "-2", LOITERING, 4, base.plusMillis(734), base.plusMillis(6234),
                STARTED.formatted(1));

        List<Map<String, Object>> feed = feed("");
        assertThat(ids(feed)).containsExactly(started, older);
        assertThat(feed.get(0).get("arrivedVia")).isEqualTo(Map.of("eventId", settled, "occurredAt", base.toString()));
        assertThat(feed.get(0)).containsEntry("foldedInto", null);
        assertThat(feed.get(1)).containsEntry("arrivedVia", null);
        assertThat(unreadCount()).isEqualTo(2);

        // 단건 조회: 접힌 SETTLED 도 열리고(arrivedVia 링크), 무엇으로 접혔는지 싣는다
        assertThat(one(settled)).containsEntry("foldedInto", started).containsEntry("arrivedVia", null);
        assertThat(one(started)).containsEntry("foldedInto", null);

        // 페이지: limit 1 로 넘겨도 접힌 행이 페이지를 차지하지 않는다
        List<Map<String, Object>> first = feed("?limit=1");
        assertThat(ids(first)).containsExactly(started);
        assertThat(ids(feed("?limit=1&before=" + first.get(0).get("occurredAt") + "&beforeId=" + started)))
                .containsExactly(older);

        // 엣지가 보낸 순서와 무관 — SSE 신호에 실을 관계
        assertThat(feedStore.foldsOf(camera, started)).isEqualTo(new EventFeedStore.Folds(List.of(settled), null));
        assertThat(feedStore.foldsOf(camera, settled)).isEqualTo(new EventFeedStore.Folds(List.of(), started));
        assertThat(feedStore.foldsOf(camera, older)).isEqualTo(EventFeedStore.Folds.NONE);

        // 검색 접기 키: 접은 STARTED 의 episode
        assertThat(search.arrivalEpisodes(Set.of(camera), List.of(settled, started, older)))
                .isEqualTo(Map.of(settled, "ep-1"));
    }

    /** 같은 도착이 아닌 것은 접지 않는다 — 조건 하나씩 어긋난 쌍. */
    @Test
    void onlyTheSameTrackProcessAndWindowFold() {
        long j = base.toEpochMilli();
        String otherTrack = save(process + "-0", TRANSIT, 4, base, Instant.ofEpochMilli(j), SETTLED);
        save(process + "-1", LOITERING, 5, base, Instant.ofEpochMilli(j + 2000), STARTED.formatted(1));

        String tooLate = save(process + "-2", TRANSIT, 6, base.plusSeconds(20), Instant.ofEpochMilli(j + 20_000), SETTLED);
        save(process + "-3", LOITERING, 6, base.plusSeconds(20), Instant.ofEpochMilli(j + 22_600), STARTED.formatted(2));

        String startedFirst = save(process + "-4", TRANSIT, 7, base.plusSeconds(40), Instant.ofEpochMilli(j + 41_000), SETTLED);
        save(process + "-5", LOITERING, 7, base.plusSeconds(40), Instant.ofEpochMilli(j + 40_000), STARTED.formatted(3));

        String exited = save(process + "-6", TRANSIT, 8, base.plusSeconds(60), Instant.ofEpochMilli(j + 60_000),
                "{\"end\":\"TRANSIT_END_EXITED_FRAME\"}");
        save(process + "-7", LOITERING, 8, base.plusSeconds(60), Instant.ofEpochMilli(j + 61_000), STARTED.formatted(4));

        String toEnded = save(process + "-8", TRANSIT, 9, base.plusSeconds(80), Instant.ofEpochMilli(j + 80_000), SETTLED);
        save(process + "-9", LOITERING, 9, base.plusSeconds(80), Instant.ofEpochMilli(j + 81_000),
                "{\"phase\":\"LOITERING_PHASE_ENDED\"}");

        // 엣지가 재시작하면 track 번호가 다시 1부터 — 다른 프로세스의 같은 번호는 다른 사람
        String otherProcess = save(process + "-10", TRANSIT, 10, base.plusSeconds(100), Instant.ofEpochMilli(j + 100_000), SETTLED);
        save(camera + "-" + (j + 99_000) + "-0", LOITERING, 10, base.plusSeconds(100), Instant.ofEpochMilli(j + 101_000),
                STARTED.formatted(5));

        assertThat(ids(feed(""))).contains(otherTrack, tooLate, startedFirst, exited, toEnded, otherProcess);
        assertThat(feed("")).allSatisfy(e -> assertThat(e.get("arrivedVia")).isNull());
        assertThat(unreadCount()).isEqualTo(12);
    }

    /** 숫자 저장(end 1, phase 없음 = STARTED)과 판정 시각이 없는 구 엣지(발생 시각으로 후퇴)도 같은 규칙. */
    @Test
    void numericEncodingsAndOldEdgesFoldToo() {
        String settled = save(process + "-0", TRANSIT, 3, base, null, "{\"end\":1}");
        String started = save(process + "-1", LOITERING, 3, base.plusMillis(2000), null, "{}");

        assertThat(ids(feed(""))).containsExactly(started);
        assertThat(one(settled)).containsEntry("foldedInto", started);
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
