package com.spatialcam.server.search;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.client.RestClient;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.qdrant.QdrantContainer;

import com.spatialcam.edge.event.v1.EventDTO;
import com.spatialcam.edge.event.v1.EventType;
import com.spatialcam.edge.event.v1.FallData;
import com.spatialcam.edge.event.v1.LoiteringData;
import com.spatialcam.edge.event.v1.LoiteringPhase;
import com.spatialcam.edge.event.v1.SceneObject;
import com.spatialcam.edge.event.v1.TransitData;
import com.spatialcam.edge.event.v1.TransitEnd;
import com.spatialcam.server.TestcontainersConfiguration;
import com.spatialcam.server.auth.AuthCookies;
import com.spatialcam.server.event.EventMapper;
import com.spatialcam.server.event.EventStore;
import com.spatialcam.server.search.IndexingWorkerTests.FakeEmbedder;
import com.spatialcam.server.search.IndexingWorkerTests.Tracker;
import com.spatialcam.server.search.RagDependencyException.Reason;

/**
 * POST /api/search 끝까지: 실제 Tomcat + Postgres + 실제 Qdrant + 실제 인덱싱 워커(가짜 임베더). 이벤트는 수신 경로의 저장
 * 포트로 넣고 워커를 깨워 인덱싱을 기다린다(sweep 은 1시간이라 테스트가 부를 때만 돈다). 기준 시각은 평가 모드의
 * referenceTime 으로 고정한다. 이름·문장은 예시.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.grpc.server.port=0",
        "spatialcam.auth.admin-password=" + SearchApiTests.ADMIN_PASSWORD,
        "spatialcam.auth.jwt-secret=dGVzdC1qd3Qtc2VjcmV0LTAxMjM0NTY3ODlhYmNkZWY=",
        "spatialcam.rag.enabled=true",
        "spatialcam.rag.eval-mode=true",
        "spatialcam.rag.indexing.start-delay=0s",
        "spatialcam.rag.indexing.sweep-interval=1h"
})
@Import({TestcontainersConfiguration.class, SearchApiTests.FakeEmbedding.class})
@Testcontainers
@ExtendWith(OutputCaptureExtension.class)
class SearchApiTests {

    static final String ADMIN_PASSWORD = "search-test-admin";
    static final String PASSWORD = "quiet-search-river";
    static final String REF = "2026-11-25T21:00:00+09:00";   // 수요일 21:00 KST

    @Container
    static final QdrantContainer QDRANT = new QdrantContainer(QdrantClientTests.IMAGE).withApiKey(QdrantClientTests.KEY);

    @DynamicPropertySource
    static void qdrant(DynamicPropertyRegistry r) {
        r.add("spatialcam.rag.qdrant.url", () -> "http://" + QDRANT.getHost() + ":" + QDRANT.getMappedPort(6333));
        r.add("spatialcam.rag.qdrant.api-key", () -> QdrantClientTests.KEY);
        r.add("spatialcam.rag.qdrant.alias", () -> "search_api");
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class FakeEmbedding {

        @Bean
        @Primary
        FakeEmbedder fakeEmbedder() {
            return new FakeEmbedder(new Tracker());
        }
    }

    @Value("${local.server.port}")
    int port;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    EventStore events;

    @Autowired
    IndexingWorker worker;

    @Autowired
    RagStatus status;

    @Autowired
    QdrantClient qdrantClient;

    @Autowired
    FakeEmbedder embedder;

    @Autowired
    SearchService searchService;

    @Autowired
    SearchStore searchStore;

    @Autowired
    tools.jackson.databind.json.JsonMapper json;

    RestClient http;
    String alice;
    String bob;
    String camA;
    String camB;

    @BeforeEach
    void setUp() throws Exception {
        // JDK HttpClient: 기본(HttpURLConnection)은 Tomcat 이 503 뒤 연결을 끊으면 POST 를 조용히 다시 보낸다(retryPost) —
        // 서버가 같은 요청을 두 번 처리해 실패 횟수·로그 검증이 틀어진다. 브라우저는 POST 를 다시 보내지 않는다.
        http = RestClient.builder().baseUrl("http://localhost:" + port)
                .requestFactory(new org.springframework.http.client.JdkClientHttpRequestFactory())
                .defaultStatusHandler(HttpStatusCode::isError, (req, res) -> { }).build();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (!status.isReady() && System.nanoTime() < deadline) {   // 기동 직후 첫 사이클이 컬렉션을 만든다
            worker.wake();
            Thread.sleep(50);
        }
        assertThat(status.isReady()).isTrue();
        embedder.down = null;
        String aliceName = newUser();
        String bobName = newUser();
        alice = login(aliceName);
        bob = login(bobName);
        camA = "cam-a-" + UUID.randomUUID();
        camB = "cam-b-" + UUID.randomUUID();
        own(aliceName, camA);
        own(bobName, camB);
        embedder.queryMeans.put("바닥에 누운 사람", "사람이 넘어졌다.");   // 이 질의는 낙상 문장과 같은 뜻
    }

    // ---------------------------------------------------------------- 의미 검색

    @Test
    @SuppressWarnings("unchecked")
    void semanticSearchRanksMyEventsOnlyAndFoldsEpisodes() throws Exception {
        String fall = save(fall(camA, "2026-11-24T19:00:00+09:00"));
        String started = save(loitering(camA, "2026-11-24T20:00:00+09:00", LoiteringPhase.LOITERING_PHASE_STARTED, "ep-a"));
        String ended = save(loitering(camA, "2026-11-24T20:30:00+09:00", LoiteringPhase.LOITERING_PHASE_ENDED, "ep-a"));
        String transit = save(transit(camA, "2026-11-25T10:00:00+09:00"));
        String bobsFall = save(fall(camB, "2026-11-24T19:00:00+09:00"));
        // 남의 카메라에 같은 episode_id 가 더 늦게 — 내 체류의 "최신 값"에 섞이면 안 된다(S-6 격리)
        String bobsStay = save(loitering(camB, "2026-11-24T21:00:00+09:00", LoiteringPhase.LOITERING_PHASE_STARTED, "ep-a"));
        indexed(fall, started, ended, transit, bobsFall, bobsStay);

        ResponseEntity<Map> res = search(alice, Map.of("query", "바닥에 누운 사람"));

        assertThat(res.getStatusCode().value()).isEqualTo(200);
        Map<String, Object> body = res.getBody();
        assertThat(body).containsEntry("query", "바닥에 누운 사람").containsEntry("noMatch", false);
        assertThat((Map<String, Object>) body.get("interpreted")).containsEntry("from", null).containsEntry("to", null)
                .containsEntry("hours", null).containsEntry("people", List.of()).containsEntry("text", "바닥에 누운 사람")
                .containsEntry("types", List.of()).containsEntry("subjects", List.of()).containsEntry("places", List.of());
        List<Map<String, Object>> items = (List<Map<String, Object>>) body.get("items");
        assertThat(ids(items)).doesNotContain(bobsFall).hasSize(3);          // 격리 + 체류 하나로 접힘
        assertThat(items.get(0)).containsEntry("eventId", fall).containsEntry("matchedBy", List.of("text"))
                .containsEntry("episodeKey", fall).containsEntry("type", "FALL").containsEntry("typeCode", 2)
                .containsEntry("cameraId", camA).containsKeys("occurredAt", "unread", "companions", "clip", "personName")
                .containsEntry("classId", 0).containsEntry("snapshotUrl", null);   // 피드와 같은 매퍼(C1 필드)
        assertThat(((Number) items.get(0).get("score")).doubleValue()).isEqualTo(1.0 / 61, org.assertj.core.data.Offset.offset(1e-9));
        assertThat(items.stream().filter(i -> "ep-a".equals(i.get("episodeKey")))).hasSize(1);
        Map<String, Object> stay = items.stream().filter(i -> "ep-a".equals(i.get("episodeKey"))).findFirst().orElseThrow();
        // 의미 순위는 STARTED 가 맞혔어도 카드는 피드와 같이 ENDED — 같은 stayStart 를 싣는다(검색 조건 필터 12-08)
        assertThat(stay).containsEntry("eventId", ended).containsEntry("phase", "ENDED").containsEntry("dwellSec", 1800.0)
                .containsEntry("stayStart", Map.of("eventId", started, "occurredAt", "2026-11-24T11:00:00Z"));

        List<Map<String, Object>> bobs = (List<Map<String, Object>>) search(bob, Map.of("query", "바닥에 누운 사람"))
                .getBody().get("items");
        assertThat(ids(bobs)).containsExactlyInAnyOrder(bobsFall, bobsStay);
        assertThat(bobs.stream().filter(i -> bobsStay.equals(i.get("eventId"))).findFirst().orElseThrow())
                .containsEntry("phase", "STARTED").containsEntry("dwellSec", 60.0);   // 내 것(Alice 의 ENDED)이 섞이지 않음
    }

    @Test
    @SuppressWarnings("unchecked")
    void timeConditionsFilterAndAreShownAsInterpreted() throws Exception {
        String fall = save(fall(camA, "2026-11-24T19:00:00+09:00"));
        String today = save(fall(camA, "2026-11-25T10:00:00+09:00"));
        indexed(fall, today);

        Map<String, Object> body = search(alice, Map.of("query", "어제 바닥에 누운 사람", "referenceTime", REF)).getBody();

        assertThat((Map<String, Object>) body.get("interpreted"))
                .containsEntry("from", "2026-11-24T00:00:00+09:00").containsEntry("to", "2026-11-25T00:00:00+09:00")
                .containsEntry("hours", null).containsEntry("text", "바닥에 누운 사람");
        assertThat(ids((List<Map<String, Object>>) body.get("items"))).containsExactly(fall);

        Map<String, Object> morning = search(alice, Map.of("query", "어제 아침 바닥에 누운 사람", "referenceTime", REF)).getBody();
        assertThat((Map<String, Object>) morning.get("interpreted")).containsEntry("hours", List.of(6, 7, 8, 9));
        assertThat(morning).containsEntry("noMatch", true).containsEntry("items", List.of());
    }

    // ---------------------------------------------------------------- 필터만 질의 (8.4)

    @Test
    @SuppressWarnings("unchecked")
    void filterOnlyQueryListsNewestFirstFoldedWithoutEmbedding() throws Exception {
        String fall = save(fall(camA, "2026-11-24T19:00:00+09:00"));
        save(loitering(camA, "2026-11-24T20:00:00+09:00", LoiteringPhase.LOITERING_PHASE_STARTED, "ep-f"));
        String ended = save(loitering(camA, "2026-11-24T20:30:00+09:00", LoiteringPhase.LOITERING_PHASE_ENDED, "ep-f"));
        save(transit(camA, "2026-11-25T10:00:00+09:00"));
        save(base(camA, "2026-11-24T21:00:00+09:00", EventType.EVENT_TYPE_UNKNOWN_DETECTED));   // 검색 대상 아님
        save(fall(camB, "2026-11-24T22:00:00+09:00"));                                        // 남의 것
        int queries = embedder.queryCalls.get();

        Map<String, Object> body = search(alice, Map.of("query", "어제", "referenceTime", REF)).getBody();

        assertThat(embedder.queryCalls.get()).isEqualTo(queries);            // 벡터 검색 안 함
        assertThat((Map<String, Object>) body.get("interpreted")).containsEntry("text", "");
        List<Map<String, Object>> items = (List<Map<String, Object>>) body.get("items");
        assertThat(ids(items)).containsExactly(ended, fall);                 // 최신순, 체류는 가장 최근 1건
        assertThat(items.get(0)).containsEntry("score", null).containsEntry("matchedBy", List.of())
                .containsEntry("episodeKey", "ep-f");

        List<Map<String, Object>> seven = (List<Map<String, Object>>) search(alice,
                Map.of("query", "어제 저녁 7시", "referenceTime", REF)).getBody().get("items");
        assertThat(ids(seven)).containsExactly(fall);                        // 18–19시만

        // 격리 양방향: 같은 질의로 bob 은 자기 것만
        List<Map<String, Object>> bobs = (List<Map<String, Object>>) search(bob,
                Map.of("query", "어제", "referenceTime", REF)).getBody().get("items");
        assertThat(ids(bobs)).hasSize(1).doesNotContain(fall, ended);
        assertThat(bobs.get(0)).containsEntry("cameraId", camB);
    }

    /**
     * 검색 결과(SearchItem 의 @JsonUnwrapped EventView)도 피드와 같은 recording 을 싣는다 — 체류 대표가 ENDED 여도 posterUrl = 같은
     * 체류 STARTED 의 클립 대표 프레임(5738a0c).
     */
    @Test
    @SuppressWarnings("unchecked")
    void searchItemsCarryTheStayPosterLikeTheFeed() throws Exception {
        String started = save(loitering(camA, "2026-11-24T20:00:00+09:00", LoiteringPhase.LOITERING_PHASE_STARTED, "ep-p"));
        String ended = save(loitering(camA, "2026-11-24T20:30:00+09:00", LoiteringPhase.LOITERING_PHASE_ENDED, "ep-p"));
        jdbc.sql("""
                        insert into clips (event_id, camera_id, object_key, content_type, size_bytes, keyframe_key)
                        values (:id, :camera, :key, 'video/mp4', 1234, :frame)
                        """).param("id", started).param("camera", camA).param("key", "clips/" + started + ".mp4")
                .param("frame", "keyframes/" + started + ".jpg").update();
        long from = java.time.OffsetDateTime.parse("2026-11-24T19:59:50+09:00").toInstant().toEpochMilli();
        long to = java.time.OffsetDateTime.parse("2026-11-24T20:31:00+09:00").toInstant().toEpochMilli();
        String run = camA + "-1-r1";
        jdbc.sql("""
                        insert into recording_segments (camera_id, run_id, segment_index, start_wall_ms, end_wall_ms,
                                                        segment_end, content_type, total_bytes, object_key)
                        values (?, ?, 0, ?, ?, 2, 'video/mp2t', 1000, ?)
                        """).params(camA, run, from, to, "segments/" + camA + "/" + run + "/0.ts").update();
        jdbc.sql("insert into segment_episodes (camera_id, episode_id, run_id, segment_index) values (?, 'ep-p', ?, 0)")
                .params(camA, run).update();

        List<Map<String, Object>> items = (List<Map<String, Object>>) search(alice,
                Map.of("query", "어제", "referenceTime", REF)).getBody().get("items");

        Map<String, Object> stay = items.stream().filter(i -> "ep-p".equals(i.get("episodeKey"))).findFirst().orElseThrow();
        assertThat(stay).containsEntry("eventId", ended).containsEntry("clip", null);
        Map<String, Object> rec = (Map<String, Object>) stay.get("recording");
        assertThat(rec).containsEntry("hls", "/api/events/" + ended + "/hls/index.m3u8");
        assertThat((String) rec.get("posterUrl")).contains("keyframes/" + started + ".jpg").contains("X-Amz-Signature");
    }

    @Test
    void userWithoutCamerasGetsNoMatchWithoutTouchingTheIndex() {
        String carol = login(newUser());
        int queries = embedder.queryCalls.get();

        ResponseEntity<Map> res = search(carol, Map.of("query", "바닥에 누운 사람"));

        assertThat(res.getStatusCode().value()).isEqualTo(200);
        assertThat(res.getBody()).containsEntry("noMatch", true).containsEntry("items", List.of());
        assertThat(embedder.queryCalls.get()).isEqualTo(queries);
    }

    // ---------------------------------------------------------------- 400 / 503

    @Test
    void invalidRequestsAre400WithoutEchoingTheQuery() {
        String secret = "엄마비밀";
        assertBadRequest(search(alice, Map.of("query", "   ")), "query is required");
        assertBadRequest(search(alice, Map.of("query", secret.repeat(51))), "at most 200");   // 204자
        assertBadRequest(search(alice, Map.of("query", secret, "referenceTime", "2026-11-25T21:00:00")), "UTC offset");
        assertBadRequest(search(alice, Map.of("referenceTime", REF)), "query is required");
        assertBadRequest(http.post().uri("/api/search").header(HttpHeaders.AUTHORIZATION, "Bearer " + alice)
                .contentType(MediaType.APPLICATION_JSON).retrieve().toEntity(Map.class), null);
        assertThat(search(alice, Map.of("query", "가".repeat(200))).getStatusCode().value()).isEqualTo(200);   // 경계
    }

    /** 의존 장애는 그 요청만 503 unavailable(고정 문구 — 내부 서비스 이름 없음), 필터만 질의는 Postgres 라 그대로 200. */
    @Test
    void dependencyFailureFailsOnlyThatSemanticRequest() {
        embedder.down = new RagDependencyException("embedding", "embed-text", Reason.IO, "ResourceAccessException");
        try {
            ResponseEntity<Map> res = search(alice, Map.of("query", "바닥에 누운 사람"));
            assertUnavailable(res, SearchController.UNAVAILABLE_TYPE.toString());
            assertThat(res.getBody()).containsEntry("detail", "search is temporarily unavailable");
            assertThat(search(alice, Map.of("query", "어제", "referenceTime", REF)).getStatusCode().value()).isEqualTo(200);
        } finally {
            embedder.down = null;
        }
        assertThat(search(alice, Map.of("query", "바닥에 누운 사람")).getStatusCode().value()).isEqualTo(200);   // 다음 요청은 다시
    }

    /**
     * 사용자 결정: 인덱서 상태는 검색을 막지 않는다. 준비 중(STARTING)·인덱싱 중단(INDEXING_STOPPED)에도 필터만 질의는 200,
     * 의미 검색도 시도해서 되면 200. 그 요청에서 질의 벡터 차원이 컬렉션과 다르면(Qdrant 400) 그 요청만 503 unavailable.
     */
    @Test
    @SuppressWarnings("unchecked")
    void indexerStateNeverBlocksSearch() throws Exception {
        String fall = save(fall(camA, "2026-11-24T19:00:00+09:00"));
        indexed(fall);

        status.restart();                                                    // 준비 중
        try {
            assertThat(search(alice, Map.of("query", "어제", "referenceTime", REF)).getStatusCode().value()).isEqualTo(200);
            assertThat(search(alice, Map.of("query", "바닥에 누운 사람")).getStatusCode().value()).isEqualTo(200);
        } finally {
            status.ready();
        }

        status.stopIndexing("test: 5 consecutive dimension mismatches");     // 인덱싱만 멈춤
        try {
            ResponseEntity<Map> filterOnly = search(alice, Map.of("query", "어제", "referenceTime", REF));
            assertThat(filterOnly.getStatusCode().value()).isEqualTo(200);
            assertThat(ids((List<Map<String, Object>>) filterOnly.getBody().get("items"))).containsExactly(fall);
            assertThat(search(alice, Map.of("query", "바닥에 누운 사람")).getStatusCode().value()).isEqualTo(200);   // 색인된 것은 검색됨

            embedder.textDim = 8;                                            // 질의 모델의 차원이 컬렉션(4d)과 다름
            assertUnavailable(search(alice, Map.of("query", "바닥에 누운 사람")), SearchController.UNAVAILABLE_TYPE.toString());
            assertThat(search(alice, Map.of("query", "어제", "referenceTime", REF)).getStatusCode().value()).isEqualTo(200);
        } finally {
            embedder.textDim = 4;
            status.resume();                                                 // 다음 테스트를 위해 처음부터(재시작과 같음)
        }
    }

    /** Qdrant 404(alias·컬렉션 없음): 의미 검색만 그 요청 503 unavailable, 필터만은 200. */
    @Test
    void missingAliasFailsSemanticSearchOnly() throws Exception {
        String fall = save(fall(camA, "2026-11-24T19:00:00+09:00"));
        indexed(fall);
        String collection = qdrantClient.aliasTarget().orElseThrow();
        rawQdrant("""
                {"actions":[{"delete_alias":{"alias_name":"search_api"}}]}
                """);
        try {
            assertUnavailable(search(alice, Map.of("query", "바닥에 누운 사람")), SearchController.UNAVAILABLE_TYPE.toString());
            assertThat(search(alice, Map.of("query", "어제", "referenceTime", REF)).getStatusCode().value()).isEqualTo(200);
        } finally {
            qdrantClient.pointAliasTo(collection);
        }
        assertThat(search(alice, Map.of("query", "바닥에 누운 사람")).getStatusCode().value()).isEqualTo(200);
    }

    /**
     * 의존 실패 로그: 연속 실패의 첫 번째만 WARN(일시 장애)·ERROR(요청 거부, 질의 차원 포함), 회복 때 INFO 1회. 어느 로그에도
     * 질의 원문이 없다.
     */
    @Test
    void failureLogsAreOncePerStreakAndNeverContainTheQuery(CapturedOutput output) {
        String secret = "엄마비밀 넘어진";
        assertThat(search(alice, Map.of("query", secret)).getStatusCode().value()).isEqualTo(200);   // 다른 테스트가 남긴 연속 실패를 끝낸다
        int before = output.getOut().length();

        embedder.down = new RagDependencyException("embedding", "embed-text", Reason.IO, "ResourceAccessException");
        try {
            int calls = embedder.queryCalls.get();
            for (int i = 0; i < 3; i++) {
                assertThat(search(alice, Map.of("query", secret)).getStatusCode().value()).isEqualTo(503);
            }
            assertThat(embedder.queryCalls.get() - calls).as("server-side calls for 3 requests").isEqualTo(3);
        } finally {
            embedder.down = null;
        }
        assertThat(search(alice, Map.of("query", secret)).getStatusCode().value()).isEqualTo(200);

        embedder.textDim = 8;                                                 // 질의 차원 ≠ 컬렉션 → Qdrant 400(거부)
        try {
            assertThat(search(alice, Map.of("query", secret)).getStatusCode().value()).isEqualTo(503);
            assertThat(search(alice, Map.of("query", secret)).getStatusCode().value()).isEqualTo(503);
        } finally {
            embedder.textDim = 4;
        }
        assertThat(search(alice, Map.of("query", secret)).getStatusCode().value()).isEqualTo(200);

        String logs = output.getOut().substring(before);
        assertThat(logs.lines().filter(l -> l.contains("WARN") && l.contains("search unavailable"))).hasSize(1);
        assertThat(logs).contains("search unavailable (1 in a row): embedding embed-text failed: ResourceAccessException");
        assertThat(logs.lines().filter(l -> l.contains("ERROR") && l.contains("search request rejected"))).hasSize(1);
        assertThat(logs).contains("search request rejected (1 in a row): qdrant query-batch failed: HTTP 400 (queryDim=8)"
                + " — check query dim vs collection / filter");
        assertThat(logs).contains("search recovered after 3 failures").contains("search recovered after 2 failures");
        assertThat(logs).contains("indexer=READY");
        assertThat(logs).doesNotContain("엄마비밀");
    }

    /** reviewer #1: 접기·자르기 전에 소유 재확인 — 표시 단계에서 빠진 후보가 있어도 10건을 채운다. */
    @Test
    @SuppressWarnings("unchecked")
    void topTenIsCountedAfterVanishedEventsAreDropped() throws Exception {
        String[] all = new String[14];
        for (int i = 0; i < all.length; i++) {
            all[i] = save(fall(camA, OffsetDateTime.parse("2026-11-24T19:00:00+09:00").plusMinutes(i).toString()));
        }
        indexed(all);
        List<Object> first = ids((List<Map<String, Object>>) search(alice, Map.of("query", "바닥에 누운 사람")).getBody().get("items"));
        assertThat(first).hasSize(10);
        jdbc.sql("delete from events where event_id in (:ids)").param("ids", first.subList(0, 4)).update();   // 색인엔 남음

        List<Object> again = ids((List<Map<String, Object>>) search(alice, Map.of("query", "바닥에 누운 사람")).getBody().get("items"));

        assertThat(again).hasSize(10).doesNotContainAnyElementsOf(first.subList(0, 4));
    }

    /**
     * 이벤트 삭제(DELETE /api/events/{id}) 뒤의 검색: 지운 이벤트는 바로 결과에서 빠지고(색인에 남아 있어도 DB 에 있는 이벤트만 낸다),
     * 워커가 곧 그 포인트를 색인에서 지운다. 다른 이벤트는 그대로 검색된다.
     */
    @Test
    @SuppressWarnings("unchecked")
    void aDeletedEventLeavesTheSearchResultsAndThenTheIndex() throws Exception {
        String gone = save(fall(camA, "2026-11-24T19:00:00+09:00"));
        String kept = save(fall(camA, "2026-11-24T19:05:00+09:00"));
        indexed(gone, kept);
        assertThat(ids((List<Map<String, Object>>) search(alice, Map.of("query", "바닥에 누운 사람")).getBody().get("items")))
                .contains(gone, kept);
        assertThat(qdrantClient.retrieve(gone)).isPresent();

        assertThat(http.delete().uri("/api/events/" + gone).header("Authorization", "Bearer " + alice)
                .retrieve().toBodilessEntity().getStatusCode().value()).isEqualTo(204);

        assertThat(ids((List<Map<String, Object>>) search(alice, Map.of("query", "바닥에 누운 사람")).getBody().get("items")))
                .contains(kept).doesNotContain(gone);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (qdrantClient.retrieve(gone).isPresent()) {
            // 워커를 직접 깨우지 않는다 — 삭제가 깨워야 한다(이 테스트의 주기 sweep 은 1 h)
            assertThat(System.nanoTime()).as("vectors of the deleted event were not removed in time").isLessThan(deadline);
            Thread.sleep(50);
        }
        assertThat(qdrantClient.retrieve(kept)).isPresent();
        deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (jdbc.sql("select count(*) from deleted_events where event_id = ? and vectors_purged_at is not null").param(gone)
                .query(Integer.class).single() == 0) {
            assertThat(System.nanoTime()).isLessThan(deadline);
            Thread.sleep(50);
        }
        assertThat(ids((List<Map<String, Object>>) search(alice, Map.of("query", "바닥에 누운 사람")).getBody().get("items")))
                .contains(kept).doesNotContain(gone);
    }

    /** reviewer #4: 의미 문장도 시간 조건도 없는 질의는 결과 없음 — 최신 10건(피드)을 주지 않는다. */
    @Test
    void queryWithNeitherMeaningNorTimeMatchesNothing() throws Exception {
        save(fall(camA, "2026-11-24T19:00:00+09:00"));
        for (String q : List.of("?", "!!", "...")) {
            ResponseEntity<Map> res = search(alice, Map.of("query", q));
            assertThat(res.getStatusCode().value()).as(q).isEqualTo(200);
            assertThat(res.getBody()).as(q).containsEntry("noMatch", true).containsEntry("items", List.of());
        }
        assertBadRequest(search(alice, Map.of("query", "  ")), "query is required");   // NBSP 만 = 빈 질의
    }

    // ---------------------------------------------------------------- 인증·CSRF·권한

    @Test
    void cookieAuthenticatedSearchNeedsTheCsrfToken() {
        String name = newUser();
        String cookie = AuthCookies.NAME + "=" + cookieValue(http.post().uri("/api/auth/login")
                .contentType(MediaType.APPLICATION_JSON).body(Map.of("username", name, "password", PASSWORD))
                .retrieve().toEntity(Map.class), AuthCookies.NAME);
        String xsrf = cookieValue(http.get().uri("/api/auth/me").header(HttpHeaders.COOKIE, cookie)
                .retrieve().toEntity(Map.class), "XSRF-TOKEN");

        int without = http.post().uri("/api/search").header(HttpHeaders.COOKIE, cookie)
                .contentType(MediaType.APPLICATION_JSON).body(Map.of("query", "바닥에 누운 사람"))
                .retrieve().toBodilessEntity().getStatusCode().value();
        int with = http.post().uri("/api/search").header(HttpHeaders.COOKIE, cookie + "; XSRF-TOKEN=" + xsrf)
                .header("X-XSRF-TOKEN", xsrf).contentType(MediaType.APPLICATION_JSON).body(Map.of("query", "바닥에 누운 사람"))
                .retrieve().toBodilessEntity().getStatusCode().value();

        assertThat(without).isEqualTo(403);
        assertThat(with).isEqualTo(200);

        // 상태 조회는 GET 이라 쿠키만으로(CSRF 토큰 없이) 된다 — 대시보드가 쓰는 방식
        ResponseEntity<Map> status = http.get().uri("/api/search/status").header(HttpHeaders.COOKIE, cookie)
                .retrieve().toEntity(Map.class);
        assertThat(status.getStatusCode().value()).isEqualTo(200);
        assertThat(status.getBody()).containsEntry("enabled", true);
    }

    @Test
    void anonymousIs401AndAdminIs403() {
        int anonymous = http.post().uri("/api/search").contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("query", "바닥에 누운 사람")).retrieve().toBodilessEntity().getStatusCode().value();
        String admin = (String) http.post().uri("/api/auth/login").contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("username", "admin", "password", ADMIN_PASSWORD)).retrieve().toEntity(Map.class)
                .getBody().get("access_token");

        assertThat(anonymous).isEqualTo(401);
        assertThat(search(admin, Map.of("query", "바닥에 누운 사람")).getStatusCode().value()).isEqualTo(403);
    }

    // ---------------------------------------------------------------- 6-3 A 사람 필터

    /** 직접 id·로컬 id(as-of)·동반 대상 모두 그 사람으로 잡고, 다른 사람·해석 전 이벤트는 거른다. 여러 이름은 OR. */
    @Test
    @SuppressWarnings("unchecked")
    void thePeopleFilterKeepsThatPersonsEventsWhereverTheyAppear(CapturedOutput output) throws Exception {
        String mom = profile(camA, "엄마");
        String dad = profile(camA, "아빠");
        String before = save(fall(camA, "2026-11-23T09:00:00+09:00").setProfileId("unknown-7"));   // 연결 전: 못 풂
        detection(camA, "unknown-7", "2026-11-23T10:00:00+09:00", mom);
        String direct = save(fall(camA, "2026-11-24T18:00:00+09:00").setProfileId(mom));
        String alias = save(fall(camA, "2026-11-24T19:00:00+09:00").setProfileId("unknown-7"));
        String companion = save(fall(camA, "2026-11-24T20:00:00+09:00")
                .addPresent(SceneObject.newBuilder().setTrackId(9).setClassId(0).setProfileId(mom)));
        String dads = save(fall(camA, "2026-11-24T21:00:00+09:00").setProfileId(dad));
        indexed(before, direct, alias, companion, dads);

        Map<String, Object> body = search(alice, Map.of("query", "엄마 바닥에 누운 사람")).getBody();

        assertThat((Map<String, Object>) body.get("interpreted")).containsEntry("people", List.of("엄마"))
                .containsEntry("text", "바닥에 누운 사람");
        assertThat(ids((List<Map<String, Object>>) body.get("items")))
                .containsExactlyInAnyOrder(direct, alias, companion);

        List<Map<String, Object>> both = (List<Map<String, Object>>) search(alice, Map.of("query", "엄마랑 아빠 바닥에 누운 사람"))
                .getBody().get("items");
        assertThat(ids(both)).containsExactlyInAnyOrder(direct, alias, companion, dads);   // OR
        assertThat(output).contains("people=1").contains("people=2").doesNotContain("엄마").doesNotContain("아빠");
    }

    /**
     * 함께(ALL, 사용자 결정 12-04): 두 사람이 한 이벤트(주체·동반)에 모두 있는 것만 — 필터만 질의와 의미 질의 모두. 함께 낱말이 없으면 OR.
     */
    @Test
    @SuppressWarnings("unchecked")
    void togetherRequiresEveryoneInTheSameEvent() throws Exception {
        String dad = profile(camA, "아빠");
        String son = profile(camA, "아들");
        String both = save(fall(camA, "2026-11-24T18:00:00+09:00").setProfileId(dad)
                .addPresent(SceneObject.newBuilder().setTrackId(9).setClassId(0).setProfileId(son)));
        String bothReversed = save(transit(camA, "2026-11-24T19:00:00+09:00").setProfileId(son)
                .addPresent(SceneObject.newBuilder().setTrackId(8).setClassId(0).setProfileId(dad)));
        String dadAlone = save(fall(camA, "2026-11-24T20:00:00+09:00").setProfileId(dad));
        String sonAlone = save(fall(camA, "2026-11-24T21:00:00+09:00").setProfileId(son));
        indexed(both, bothReversed, dadAlone, sonAlone);

        Map<String, Object> together = search(alice, Map.of("query", "아빠랑 아들 함께")).getBody();
        assertThat((Map<String, Object>) together.get("interpreted")).containsEntry("peopleMode", "ALL")
                .containsEntry("text", "").containsEntry("people", List.of("아빠", "아들"));
        assertThat(ids((List<Map<String, Object>>) together.get("items"))).containsExactly(bothReversed, both);

        List<Map<String, Object>> semantic = (List<Map<String, Object>>) search(alice,
                Map.of("query", "아빠랑 아들 같이 바닥에 누운 사람")).getBody().get("items");
        assertThat(ids(semantic)).containsExactlyInAnyOrder(both, bothReversed);

        Map<String, Object> either = search(alice, Map.of("query", "아빠랑 아들")).getBody();
        assertThat((Map<String, Object>) either.get("interpreted")).containsEntry("peopleMode", "ANY");
        assertThat(ids((List<Map<String, Object>>) either.get("items")))
                .containsExactlyInAnyOrder(both, bothReversed, dadAlone, sonAlone);
    }

    /** 함께인데 같이 나온 이벤트가 없으면 결과 없음(임베딩·Qdrant 를 부르지 않는다). */
    @Test
    void togetherWithoutASharedEventIsANoMatch() {
        String dad = profile(camA, "아빠");
        String son = profile(camA, "아들");
        save(fall(camA, "2026-11-24T18:00:00+09:00").setProfileId(dad));
        save(fall(camA, "2026-11-24T19:00:00+09:00").setProfileId(son));
        int queries = embedder.queryCalls.get();

        assertThat(search(alice, Map.of("query", "아빠랑 아들 같이 바닥에 누운 사람")).getBody())
                .containsEntry("noMatch", true).containsEntry("items", List.of());
        assertThat(search(alice, Map.of("query", "아빠랑 아들 함께")).getBody()).containsEntry("items", List.of());
        assertThat(embedder.queryCalls.get()).isEqualTo(queries);
    }

    /** 이름만(또는 이름 + 시간) = 필터만 질의 — Postgres 에서 그 사람의 최신 이벤트. */
    @Test
    @SuppressWarnings("unchecked")
    void aNameAloneListsThatPersonsNewestEvents() throws Exception {
        String mom = profile(camA, "엄마");
        String older = save(fall(camA, "2026-11-24T18:00:00+09:00").setProfileId(mom));
        String newer = save(transit(camA, "2026-11-24T19:00:00+09:00").setProfileId(mom));
        save(fall(camA, "2026-11-24T20:00:00+09:00"));                                   // 다른 사람

        Map<String, Object> body = search(alice, Map.of("query", "엄마")).getBody();
        assertThat(body).containsEntry("noMatch", false);
        assertThat(ids((List<Map<String, Object>>) body.get("items"))).containsExactly(newer, older);
        assertThat((List<Map<String, Object>>) body.get("items")).allSatisfy(i ->          // EventView 필드 그대로(12-04)
                assertThat(i).containsEntry("phase", null).containsEntry("dwellSec", null));

        List<Map<String, Object>> yesterday = (List<Map<String, Object>>) search(alice,
                Map.of("query", "어제 저녁 엄마", "referenceTime", REF)).getBody().get("items");
        assertThat(ids(yesterday)).containsExactly(newer, older);                         // 11-24 18–22시
    }

    /** 그 사람의 이벤트가 없으면 임베딩·Qdrant 를 부르지 않고 결과 없음. */
    @Test
    void aPersonWithoutEventsIsANoMatchWithoutCallingTheIndex() {
        profile(camA, "할머니");
        save(fall(camA, "2026-11-24T18:00:00+09:00"));
        int queries = embedder.queryCalls.get();

        Map<String, Object> body = search(alice, Map.of("query", "할머니 바닥에 누운 사람")).getBody();

        assertThat(body).containsEntry("noMatch", true).containsEntry("items", List.of());
        assertThat(embedder.queryCalls.get()).isEqualTo(queries);
    }

    /** 격리: 남의 카메라 프로필 이름은 내 질의의 이름이 아니고, 같은 이름이어도 남의 이벤트는 안 나온다(양방향). 삭제된 프로필 이름도 아님. */
    @Test
    @SuppressWarnings("unchecked")
    void namesAndPeopleAreIsolatedByOwner() throws Exception {
        String aliceMom = profile(camA, "엄마");
        String bobMom = profile(camB, "엄마");
        profile(camB, "삼촌");
        jdbc.sql("insert into profiles (profile_id, camera_id, name, deleted) values (:id, :camera, '이모', true)")
                .param("id", "p-" + UUID.randomUUID()).param("camera", camA).update();
        String mine = save(fall(camA, "2026-11-24T18:00:00+09:00").setProfileId(aliceMom));
        String bobs = save(fall(camB, "2026-11-24T18:00:00+09:00").setProfileId(bobMom));
        indexed(mine, bobs);

        assertThat(ids((List<Map<String, Object>>) search(alice, Map.of("query", "엄마 바닥에 누운 사람")).getBody().get("items")))
                .containsExactly(mine);
        assertThat(ids((List<Map<String, Object>>) search(bob, Map.of("query", "엄마 바닥에 누운 사람")).getBody().get("items")))
                .containsExactly(bobs);
        assertThat((Map<String, Object>) search(alice, Map.of("query", "삼촌 바닥에 누운 사람")).getBody().get("interpreted"))
                .containsEntry("people", List.of());                                       // 남의 이름은 이름이 아니다
        assertThat((Map<String, Object>) search(alice, Map.of("query", "이모 바닥에 누운 사람")).getBody().get("interpreted"))
                .containsEntry("people", List.of());                                       // 삭제된 프로필
    }

    /** 상한을 넘으면 최신 것만(WARN, 개수만). 저장소는 최신 순으로 limit 개. */
    @Test
    @SuppressWarnings("unchecked")
    void thePeopleCapKeepsTheNewestEvents(CapturedOutput output) throws Exception {
        String mom = profile(camA, "엄마");
        String e1 = save(fall(camA, "2026-11-24T18:00:00+09:00").setProfileId(mom));
        String e2 = save(fall(camA, "2026-11-24T19:00:00+09:00").setProfileId(mom));
        String e3 = save(fall(camA, "2026-11-24T20:00:00+09:00").setProfileId(mom));
        indexed(e1, e2, e3);

        assertThat(searchStore.eventsWithPeople(java.util.Set.of(camA), java.util.Set.of(mom), null, null, 2))
                .containsExactly(e3, e2);
        org.springframework.test.util.ReflectionTestUtils.invokeMethod(searchService, "peopleMaxEvents", 2);
        try {
            List<Map<String, Object>> items = (List<Map<String, Object>>) search(alice,
                    Map.of("query", "엄마 바닥에 누운 사람")).getBody().get("items");
            assertThat(ids(items)).containsExactlyInAnyOrder(e3, e2);
            assertThat(output).contains("people condition matched more than 2 events");
        } finally {
            org.springframework.test.util.ReflectionTestUtils.invokeMethod(searchService, "peopleMaxEvents",
                    SearchService.DEFAULT_PEOPLE_MAX_EVENTS);
        }
    }

    // ---------------------------------------------------------------- 6-3 B 임계

    /** 1위가 임계를 못 넘으면 noMatch, 시간·사람 조건이 있으면 τ′. 필터만 질의는 임계 없음. 기본(−1)은 지금 동작. */
    @Test
    @SuppressWarnings("unchecked")
    void theThresholdTurnsWeakTopResultsIntoNoMatch(CapturedOutput output) throws Exception {
        String fall = save(fall(camA, "2026-11-24T19:00:00+09:00"));
        indexed(fall);
        // 1위 text cosine 이 1 이하라 τ=1 은 못 넘고(1 은 범위 끝 — 같은 벡터도 부동소수 오차로 1 미만일 수 있다), τ′=−1 은 넘는다
        setThresholds(new SearchThresholds(1, 1, 1, new SearchThresholds.Signals(-1, -1, -1)));
        try {
            Map<String, Object> strict = search(alice, Map.of("query", "빨간 우산")).getBody();
            assertThat(strict).containsEntry("noMatch", true).containsEntry("items", List.of());
            assertThat(output).contains("top result below the threshold").doesNotContain("빨간 우산");

            Map<String, Object> timed = search(alice, Map.of("query", "어제 빨간 우산", "referenceTime", REF)).getBody();
            assertThat(timed).containsEntry("noMatch", false);                       // 시간 조건 → τ′
            assertThat(ids((List<Map<String, Object>>) timed.get("items"))).containsExactly(fall);

            Map<String, Object> filterOnly = search(alice, Map.of("query", "어제", "referenceTime", REF)).getBody();
            assertThat(filterOnly).containsEntry("noMatch", false);                  // 필터만 질의는 임계 없음
        } finally {
            setThresholds(SearchThresholds.NONE);
        }
        assertThat(search(alice, Map.of("query", "빨간 우산")).getBody()).containsEntry("noMatch", false);   // 기본
    }

    /** 검토 S3: CLIP 질의가 degrade 되면 text 신호만으로 판정한다(frame·person 임계는 쓰이지 않음). */
    @Test
    void aDegradedImageQueryIsJudgedByTheTextSignalAlone() throws Exception {
        String fall = save(fall(camA, "2026-11-24T19:00:00+09:00"));
        indexed(fall);
        setThresholds(new SearchThresholds(1, -1, -1, new SearchThresholds.Signals(1, -1, -1)));
        embedder.clipDown = new RagDependencyException("embedding", "embed-clip-text", 503);
        try {
            assertThat(search(alice, Map.of("query", "빨간 우산")).getBody()).containsEntry("noMatch", true);
        } finally {
            embedder.clipDown = null;
            setThresholds(SearchThresholds.NONE);
        }
    }

    /** 검토 S3: 1위가 image 신호에만 나와도(text 벡터 없음) 그 신호의 cosine 으로 통과한다. */
    @Test
    @SuppressWarnings("unchecked")
    void aTopResultFoundOnlyByImageSignalsPassesOnThoseSignals() throws Exception {
        String pictured = save(fall(camA, "2026-11-24T18:00:00+09:00"));
        String plain = save(fall(camA, "2026-11-24T19:00:00+09:00"));
        indexed(pictured, plain);
        float[] clip = FakeEmbedder.vector("clip:" + "빨간 우산", 3);
        qdrantClient.deleteVectors(pictured, List.of(QdrantClient.TEXT));
        qdrantClient.updateVectors(pictured, Map.of(QdrantClient.FRAME, clip, QdrantClient.PERSON, clip));
        setThresholds(new SearchThresholds(1, 0.9, 0.9, new SearchThresholds.Signals(1, 0.9, 0.9)));
        try {
            Map<String, Object> body = search(alice, Map.of("query", "빨간 우산")).getBody();

            assertThat(body).containsEntry("noMatch", false);
            List<Map<String, Object>> items = (List<Map<String, Object>>) body.get("items");
            assertThat(items.get(0)).containsEntry("eventId", pictured)
                    .containsEntry("matchedBy", List.of("frame", "person"));
        } finally {
            setThresholds(SearchThresholds.NONE);
        }
    }

    /** 검토 S-1: 대소문자·공백·정규화만 다른 두 이름은 한 사람 조건 — 어느 프로필도 빠지지 않는다(대문자 질의 포함). */
    @Test
    @SuppressWarnings("unchecked")
    void namesDifferingOnlyInCaseOrSpacingFilterTogether() {
        String upper = profile(camA, "Jisu");
        String lower = profile(camA, "jisu");
        String legacy = profile(camA, "엄마 ");                                    // 정규화 전에 저장된 이름(예전 데이터)
        String plain = profile(camA, "엄마");
        String a = save(fall(camA, "2026-11-24T18:00:00+09:00").setProfileId(upper));
        String b = save(fall(camA, "2026-11-24T19:00:00+09:00").setProfileId(lower));
        String c = save(fall(camA, "2026-11-24T20:00:00+09:00").setProfileId(legacy));
        String d = save(fall(camA, "2026-11-24T21:00:00+09:00").setProfileId(plain));

        assertThat(ids((List<Map<String, Object>>) search(alice, Map.of("query", "jisu")).getBody().get("items")))
                .containsExactlyInAnyOrder(a, b);
        assertThat(ids((List<Map<String, Object>>) search(alice, Map.of("query", "JISU")).getBody().get("items")))
                .containsExactlyInAnyOrder(a, b);
        assertThat(ids((List<Map<String, Object>>) search(alice, Map.of("query", "엄마")).getBody().get("items")))
                .containsExactlyInAnyOrder(c, d);
        assertThat((List<Object>) interpreted(alice, "jisu 엄마").get("people")).hasSize(2);
    }

    /** 검토 S7: 필터만 질의도 같은 이름의 남의 이벤트는 안 나온다(양방향). */
    @Test
    @SuppressWarnings("unchecked")
    void aNameAloneIsIsolatedByOwnerToo() {
        String aliceMom = profile(camA, "엄마");
        String bobMom = profile(camB, "엄마");
        String mine = save(fall(camA, "2026-11-24T18:00:00+09:00").setProfileId(aliceMom));
        String bobs = save(fall(camB, "2026-11-24T18:00:00+09:00").setProfileId(bobMom));

        assertThat(ids((List<Map<String, Object>>) search(alice, Map.of("query", "엄마")).getBody().get("items")))
                .containsExactly(mine);
        assertThat(ids((List<Map<String, Object>>) search(bob, Map.of("query", "엄마")).getBody().get("items")))
                .containsExactly(bobs);
    }

    /** 검토 S7: 실제 삭제 API(DELETE /api/profiles/{id}) 뒤에는 그 이름이 더는 이름이 아니다 — 요청마다 읽으므로 바로. */
    @Test
    void aDeletedProfileStopsBeingANameRightAway() {
        String mom = profile(camA, "엄마");
        save(fall(camA, "2026-11-24T18:00:00+09:00").setProfileId(mom));
        assertThat(interpreted(alice, "엄마")).containsEntry("people", List.of("엄마"));

        assertThat(http.delete().uri("/api/profiles/" + mom).header(HttpHeaders.AUTHORIZATION, "Bearer " + alice)
                .retrieve().toBodilessEntity().getStatusCode().value()).isEqualTo(204);

        assertThat(interpreted(alice, "엄마")).containsEntry("people", List.of());
    }

    /**
     * 6-3 C 검토 S-3: 실제 프로필 API(이름 변경·삭제 → ProfileService → ProfileChanged AFTER_COMMIT)만으로 워커가 깨어 문장을 다시
     * 쓴다 — sweep 은 1시간이라 이 시험에서는 리스너만이 깨운다.
     */
    @Test
    void renamingAndDeletingAProfileReRendersItsEventsThroughTheListener() throws Exception {
        String mom = profile(camA, "엄마");
        String fall = save(fall(camA, "2026-11-24T18:00:00+09:00").setProfileId(mom));
        indexed(fall);
        String named = textHash(fall);

        assertThat(http.patch().uri("/api/profiles/" + mom).header(HttpHeaders.AUTHORIZATION, "Bearer " + alice)
                .contentType(MediaType.APPLICATION_JSON).body(Map.of("name", "어머니"))
                .retrieve().toBodilessEntity().getStatusCode().value()).isEqualTo(200);
        String renamed = awaitHashChange(fall, named);
        assertThat(renamed).isEqualTo(KoreanSentenceRenderer.hash("어머니가 넘어졌다."));

        assertThat(http.delete().uri("/api/profiles/" + mom).header(HttpHeaders.AUTHORIZATION, "Bearer " + alice)
                .retrieve().toBodilessEntity().getStatusCode().value()).isEqualTo(204);
        // 지운 사람은 이름 없이 — 엣지가 보낸 id 는 남아 있어 "등록되지 않은 사람"(이름은 문장에서 빠진다)
        assertThat(awaitHashChange(fall, renamed)).isEqualTo(KoreanSentenceRenderer.hash("등록되지 않은 사람이 넘어졌다."));
    }

    /** 6-3 D: 설명을 고치면(실제 PATCH API) 워커가 깨어 그 문장으로 재임베딩 → 그 뜻의 질의로 찾힌다. */
    @Test
    @SuppressWarnings("unchecked")
    void anEditedDescriptionIsSearchable() throws Exception {
        String fall = save(fall(camA, "2026-11-24T18:00:00+09:00"));
        String other = save(fall(camA, "2026-11-24T19:00:00+09:00"));
        indexed(fall, other);
        String before = textHash(fall);
        embedder.queryMeans.put("미끄러진 할머니", "할머니가 소파에서 미끄러졌다");   // 조건 낱말 없는 질의(소파 = 위치 조건)

        Map<String, Object> view = http.patch().uri("/api/events/" + fall + "/tag")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + alice).contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("text", "할머니가 소파에서 미끄러졌다")).retrieve().toEntity(Map.class).getBody();
        assertThat(view).containsEntry("description", "할머니가 소파에서 미끄러졌다");
        assertThat(awaitHashChange(fall, before)).isEqualTo(KoreanSentenceRenderer.hash("할머니가 소파에서 미끄러졌다"));

        List<Map<String, Object>> items = (List<Map<String, Object>>) search(alice, Map.of("query", "미끄러진 할머니"))
                .getBody().get("items");
        assertThat(items.get(0)).containsEntry("eventId", fall).containsEntry("description", "할머니가 소파에서 미끄러졌다");
    }

    private String textHash(String eventId) {
        return jdbc.sql("select text_hash from event_index where event_id = :id").param("id", eventId)
                .query(String.class).optional().orElse(null);
    }

    /** 워커를 직접 깨우지 않고 기다린다(리스너 확인). */
    private String awaitHashChange(String eventId, String before) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (System.nanoTime() < deadline) {
            String now = textHash(eventId);
            if (now != null && !now.equals(before)) {
                return now;
            }
            Thread.sleep(100);
        }
        throw new AssertionError("the sentence was not re-rendered in time");
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> interpreted(String token, String query) {
        return (Map<String, Object>) search(token, Map.of("query", query)).getBody().get("interpreted");
    }

    private void setThresholds(SearchThresholds t) {
        org.springframework.test.util.ReflectionTestUtils.invokeMethod(searchService, "thresholds", t);
    }

    // ---------------------------------------------------------------- 6-2 이미지 신호

    @Test
    @SuppressWarnings("unchecked")
    void imageSignalsJoinTheRankingThroughRrf() throws Exception {
        String plain = save(fall(camA, "2026-11-24T19:00:00+09:00"));
        String pictured = save(fall(camA, "2026-11-24T18:00:00+09:00"));
        indexed(plain, pictured);
        // 대표 프레임 벡터가 질의의 CLIP 벡터와 같은 이벤트(워커가 만든 포인트에 더함 — 텍스트는 보존)
        qdrantClient.updateVectors(pictured, Map.of(QdrantClient.FRAME,
                FakeEmbedder.vector("clip:" + "사람이 넘어졌다.", 3)));

        List<Map<String, Object>> items = (List<Map<String, Object>>) search(alice, Map.of("query", "바닥에 누운 사람"))
                .getBody().get("items");

        assertThat(items.get(0)).containsEntry("eventId", pictured)
                .containsEntry("matchedBy", List.of("text", "frame"));               // 두 신호 합 → 1위
        assertThat(items.stream().filter(i -> plain.equals(i.get("eventId"))).findFirst().orElseThrow())
                .containsEntry("matchedBy", List.of("text"));
    }

    // ---------------------------------------------------------------- 검색 조건 필터(12-08)

    /**
     * "머무는 영상" 에 넘어짐이 섞이던 문제: 규칙 해석(LLM 이 꺼진 시험 기본)이 종류 조건을 뽑아 필터만 질의 — 체류만, 피드와 같은 ENDED
     * 카드. 의미 문장이 남아도(거실에서) 같은 종류 조건이 Qdrant type 필터로 걸린다.
     */
    @Test
    @SuppressWarnings("unchecked")
    void aStayQueryFindsStaysOnlyAndShowsTheLeaveCardLikeTheFeed() throws Exception {
        String fall = save(fall(camA, "2026-11-24T19:00:00+09:00"));
        String started = save(loitering(camA, "2026-11-24T20:00:00+09:00", LoiteringPhase.LOITERING_PHASE_STARTED, "ep-s"));
        String ended = save(loitering(camA, "2026-11-24T20:30:00+09:00", LoiteringPhase.LOITERING_PHASE_ENDED, "ep-s"));
        String ongoing = save(loitering(camA, "2026-11-24T22:00:00+09:00", LoiteringPhase.LOITERING_PHASE_STARTED, "ep-t"));
        String transit = save(transit(camA, "2026-11-25T10:00:00+09:00"));
        indexed(fall, started, ended, ongoing, transit);
        int queries = embedder.queryCalls.get();

        Map<String, Object> body = search(alice, Map.of("query", "머무는 영상")).getBody();

        assertThat((Map<String, Object>) body.get("interpreted")).containsEntry("types", List.of("LOITERING"))
                .containsEntry("subjects", List.of()).containsEntry("places", List.of()).containsEntry("text", "");
        List<Map<String, Object>> items = (List<Map<String, Object>>) body.get("items");
        assertThat(ids(items)).containsExactly(ongoing, ended).doesNotContain(fall, transit);
        assertThat(items.get(1)).containsEntry("stayStart", Map.of("eventId", started, "occurredAt", "2026-11-24T11:00:00Z"))
                .containsEntry("phase", "ENDED");
        assertThat(items.get(0)).containsEntry("phase", "STARTED").containsEntry("stayStart", null);   // 머무는 중
        assertThat(embedder.queryCalls.get()).isEqualTo(queries);                                    // 필터만

        List<Map<String, Object>> semantic = (List<Map<String, Object>>) search(alice, Map.of("query", "거실에서 머무는"))
                .getBody().get("items");
        assertThat(ids(semantic)).containsExactlyInAnyOrder(ended, ongoing);                           // 넘어짐·이동 없음
        assertThat(semantic).allSatisfy(i -> assertThat(i).containsEntry("type", "LOITERING"));
    }

    /**
     * 위치 조건: event_places(V14) ⨝ 내 카메라만 — 다른 계정 카메라의 같은 가구 이벤트는 필터만·의미 질의 모두에서 나오지 않는다(양방향).
     * 응답 interpreted.places 는 서버의 한국어 이름을 싣는다.
     */
    @Test
    @SuppressWarnings("unchecked")
    void placeConditionsSearchOnlyMyCamerasEventPlaces() throws Exception {
        String mine = save(fall(camA, "2026-11-24T19:00:00+09:00"));
        String mineInFront = save(fall(camA, "2026-11-24T19:30:00+09:00"));
        String mineElsewhere = save(fall(camA, "2026-11-24T20:00:00+09:00"));
        String bobs = save(fall(camB, "2026-11-24T19:00:00+09:00"));
        place(mine, 57, 1);
        place(mineInFront, 57, 2);
        place(bobs, 57, 1);
        indexed(mine, mineInFront, mineElsewhere, bobs);

        Map<String, Object> body = search(alice, Map.of("query", "소파 위에서 넘어진")).getBody();
        assertThat((Map<String, Object>) body.get("interpreted")).containsEntry("types", List.of("FALL"))
                .containsEntry("text", "")
                .containsEntry("places", List.of(Map.of("classId", 57, "name", "소파", "relation", "ON")));
        assertThat(ids((List<Map<String, Object>>) body.get("items"))).containsExactly(mine);

        List<Map<String, Object>> any = (List<Map<String, Object>>) search(alice, Map.of("query", "소파에서 넘어진"))
                .getBody().get("items");
        assertThat(ids(any)).containsExactly(mineInFront, mine);                                       // 관계 무관
        Map<String, Object> anyPlace = (Map<String, Object>) ((List<Object>) interpreted(alice, "소파에서 넘어진")
                .get("places")).get(0);
        assertThat(anyPlace).containsEntry("relation", null).containsEntry("name", "소파");

        // 의미 질의 + 위치: 후보 id(has_id)가 내 카메라의 그 가구 이벤트뿐
        List<Map<String, Object>> semantic = (List<Map<String, Object>>) search(alice,
                Map.of("query", "소파 위에서 바닥에 누운 사람")).getBody().get("items");
        assertThat(ids(semantic)).containsExactly(mine);
        List<Map<String, Object>> bobsView = (List<Map<String, Object>>) search(bob,
                Map.of("query", "소파 위에서 바닥에 누운 사람")).getBody().get("items");
        assertThat(ids(bobsView)).containsExactly(bobs);

        // 저장소: 같은 가구가 남의 카메라에 있어도 내 카메라 목록 밖은 안 나온다
        assertThat(searchStore.eventsAtPlaces(java.util.Set.of(camA), List.of(new ParsedQuery.Place(57, "ON")), null, null, 10))
                .containsExactly(mine);
        assertThat(searchStore.eventsAtPlaces(java.util.Set.of(camA), List.of(new ParsedQuery.Place(57, null)), null, null, 10))
                .containsExactly(mineInFront, mine);
        assertThat(searchStore.eventsAtPlaces(java.util.Set.of(camB), List.of(new ParsedQuery.Place(57, null)), null, null, 10))
                .containsExactly(bobs);
        assertThat(searchStore.eventsAtPlaces(java.util.Set.of(camA), List.of(new ParsedQuery.Place(62, null)), null, null, 10))
                .isEmpty();
    }

    /** 주체 조건(고양이)과 낯선 사람(UNKNOWN_DETECTED — 색인되지 않으므로 Postgres 최신순). */
    @Test
    @SuppressWarnings("unchecked")
    void subjectAndStrangerConditionsFilterInPostgres() throws Exception {
        String cat = save(loitering(camA, "2026-11-24T19:00:00+09:00", LoiteringPhase.LOITERING_PHASE_STARTED, "ep-c")
                .setClassId(15));
        String person = save(loitering(camA, "2026-11-24T20:00:00+09:00", LoiteringPhase.LOITERING_PHASE_STARTED, "ep-p2"));
        String stranger = save(base(camA, "2026-11-24T21:00:00+09:00", EventType.EVENT_TYPE_UNKNOWN_DETECTED));
        String bobsStranger = save(base(camB, "2026-11-24T21:00:00+09:00", EventType.EVENT_TYPE_UNKNOWN_DETECTED));
        indexed(cat, person);

        Map<String, Object> cats = search(alice, Map.of("query", "고양이")).getBody();
        assertThat((Map<String, Object>) cats.get("interpreted")).containsEntry("subjects", List.of("cat"));
        assertThat(ids((List<Map<String, Object>>) cats.get("items"))).containsExactly(cat);

        Map<String, Object> strangers = search(alice, Map.of("query", "낯선 사람")).getBody();
        assertThat((Map<String, Object>) strangers.get("interpreted")).containsEntry("types", List.of("UNKNOWN_DETECTED"))
                .containsEntry("text", "");
        assertThat(ids((List<Map<String, Object>>) strangers.get("items"))).containsExactly(stranger)
                .doesNotContain(bobsStranger);

        // 모르는 사람이 넘어진 = 넘어짐(감지 카드가 아니다), "모르는 사람이" 는 의미 문장으로 남는다
        assertThat(interpreted(alice, "모르는 사람이 넘어진")).containsEntry("types", List.of("FALL"))
                .containsEntry("text", "모르는 사람이");
    }

    /**
     * 사람 조건 + 새 조건 결합(리뷰 테스트 공백): 사람 ∧ 종류, 사람 ∩ 위치, 셋 모두 — 필터만 질의(Postgres 한 문장)와 의미 질의(사람 id ∩
     * 위치 후보 id → has_id, 종류 → Qdrant type) 각각.
     */
    @Test
    @SuppressWarnings("unchecked")
    void peopleAndTheNewConditionsNarrowTogether() throws Exception {
        String mom = profile(camA, "엄마");
        String momFall = save(fall(camA, "2026-11-24T18:00:00+09:00").setProfileId(mom));
        String momFallOnCouch = save(fall(camA, "2026-11-24T18:30:00+09:00").setProfileId(mom));
        String momStayOnCouch = save(loitering(camA, "2026-11-24T19:00:00+09:00", LoiteringPhase.LOITERING_PHASE_STARTED,
                "ep-mom").setProfileId(mom));
        String othersFallOnCouch = save(fall(camA, "2026-11-24T20:00:00+09:00"));
        place(momFallOnCouch, 57, 1);
        place(momStayOnCouch, 57, 1);
        place(othersFallOnCouch, 57, 1);
        indexed(momFall, momFallOnCouch, momStayOnCouch, othersFallOnCouch);

        // 사람 ∧ 종류
        Map<String, Object> falls = search(alice, Map.of("query", "엄마가 넘어진")).getBody();
        assertThat((Map<String, Object>) falls.get("interpreted")).containsEntry("people", List.of("엄마"))
                .containsEntry("types", List.of("FALL")).containsEntry("text", "");
        assertThat(ids((List<Map<String, Object>>) falls.get("items"))).containsExactly(momFallOnCouch, momFall);
        assertThat(ids((List<Map<String, Object>>) search(alice, Map.of("query", "엄마가 거실에서 넘어진")).getBody()
                .get("items"))).containsExactlyInAnyOrder(momFall, momFallOnCouch);

        // 사람 ∩ 위치 — 남의 같은 가구 넘어짐·엄마의 다른 곳 넘어짐은 빠진다
        Map<String, Object> onCouch = search(alice, Map.of("query", "엄마 소파 위에")).getBody();
        assertThat((Map<String, Object>) onCouch.get("interpreted")).containsEntry("text", "")
                .containsEntry("places", List.of(Map.of("classId", 57, "name", "소파", "relation", "ON")));
        assertThat(ids((List<Map<String, Object>>) onCouch.get("items"))).containsExactly(momStayOnCouch, momFallOnCouch);
        assertThat(ids((List<Map<String, Object>>) search(alice, Map.of("query", "엄마 소파 위에서 바닥에 누운 사람"))
                .getBody().get("items"))).containsExactlyInAnyOrder(momStayOnCouch, momFallOnCouch);

        // 사람 ∧ 종류 ∧ 위치
        assertThat(ids((List<Map<String, Object>>) search(alice, Map.of("query", "엄마가 소파 위에서 넘어진")).getBody()
                .get("items"))).containsExactly(momFallOnCouch);
        assertThat(ids((List<Map<String, Object>>) search(alice, Map.of("query", "엄마가 소파 위에서 거실 쪽으로 넘어진"))
                .getBody().get("items"))).containsExactly(momFallOnCouch);
    }

    /** 위치 여럿은 ANY, 관계는 위치마다(ON·IN_FRONT·무관 섞임) — API(규칙 해석)와 저장소 두 경로(리뷰 테스트 공백). */
    @Test
    @SuppressWarnings("unchecked")
    void severalPlacesMatchAnyEachWithItsOwnRelation() throws Exception {
        String couchOn = save(fall(camA, "2026-11-24T19:00:00+09:00"));
        String couchFront = save(fall(camA, "2026-11-24T19:10:00+09:00"));
        String tvFront = save(fall(camA, "2026-11-24T19:20:00+09:00"));
        String tvOn = save(fall(camA, "2026-11-24T19:30:00+09:00"));
        String bedOn = save(fall(camA, "2026-11-24T19:40:00+09:00"));
        place(couchOn, 57, 1);
        place(couchFront, 57, 2);
        place(tvFront, 62, 2);
        place(tvOn, 62, 1);
        place(bedOn, 59, 1);
        indexed(couchOn, couchFront, tvFront, tvOn, bedOn);

        Map<String, Object> body = search(alice, Map.of("query", "TV 앞 소파 위에서 넘어진")).getBody();
        assertThat((List<Object>) ((Map<String, Object>) body.get("interpreted")).get("places")).containsExactly(
                Map.of("classId", 57, "name", "소파", "relation", "ON"),
                Map.of("classId", 62, "name", "TV", "relation", "IN_FRONT"));
        assertThat(ids((List<Map<String, Object>>) body.get("items"))).containsExactly(tvFront, couchOn);
        assertThat(ids((List<Map<String, Object>>) search(alice, Map.of("query", "TV 앞 소파 위에서 바닥에 누운 사람"))
                .getBody().get("items"))).containsExactlyInAnyOrder(tvFront, couchOn);
        // 관계 무관(근처) + ON
        assertThat(ids((List<Map<String, Object>>) search(alice, Map.of("query", "침대 근처 소파 위 넘어진")).getBody()
                .get("items"))).containsExactly(bedOn, couchOn);

        // 저장소: ON 하나 + 무관 하나 → 소파 위, TV 의 모든 관계
        List<ParsedQuery.Place> mixed = List.of(new ParsedQuery.Place(57, "ON"), new ParsedQuery.Place(62, null));
        assertThat(searchStore.newest(java.util.Set.of(camA), null, null, null, null, null,
                new SearchStore.Conditions(java.util.Set.of(), java.util.Set.of(), mixed), 10))
                .extracting(SearchStore.Folded::eventId).containsExactly(tvOn, tvFront, couchOn);
        assertThat(searchStore.eventsAtPlaces(java.util.Set.of(camA), mixed, null, null, 10))
                .containsExactly(tvOn, tvFront, couchOn);
    }

    /** 낯선 사람 검색은 피드처럼 삭제된 사람의 감지 기록을 뺀다 — 저장소 SQL 단계에서(표시 단계에서 빠져 결과가 모자라지 않게). */
    @Test
    @SuppressWarnings("unchecked")
    void strangerSearchLeavesOutErasedPeople() {
        String erasedProfile = profile(camA, "이모");
        String erased = detection(camA, "unknown-3", "2026-11-24T20:00:00+09:00", erasedProfile);
        jdbc.sql("update profiles set deleted = true where profile_id = :id").param("id", erasedProfile).update();
        String stranger = save(base(camA, "2026-11-24T19:00:00+09:00", EventType.EVENT_TYPE_UNKNOWN_DETECTED));

        assertThat(ids((List<Map<String, Object>>) search(alice, Map.of("query", "낯선 사람")).getBody().get("items")))
                .containsExactly(stranger).doesNotContain(erased);
        assertThat(searchStore.newest(java.util.Set.of(camA), null, null, null, null, null,
                new SearchStore.Conditions(java.util.Set.of(4), java.util.Set.of(), List.of()), 10))
                .extracting(SearchStore.Folded::eventId).containsExactly(stranger);
    }

    /**
     * 체류에 ENDED 가 여럿이면(재전송 등) 카드는 피드처럼 가장 이른 ENDED 이고 단계·머문 시간도 그 이벤트의 것(검토 N1) — 필터만
     * 질의(체류마다 최신 1건 = 나중 ENDED 를 고르던 경로)와 의미 질의(카드는 처음 ENDED, 머문 시간은 나중 ENDED 이던 경로) 모두.
     */
    @Test
    @SuppressWarnings("unchecked")
    void aStayWithTwoEndedEventsShowsTheFirstLikeTheFeed() throws Exception {
        String started = save(loitering(camA, "2026-11-24T20:00:00+09:00", LoiteringPhase.LOITERING_PHASE_STARTED, "ep-2e"));
        String firstEnd = save(loitering(camA, "2026-11-24T20:30:00+09:00", LoiteringPhase.LOITERING_PHASE_ENDED, "ep-2e"));
        String laterEnd = save(base(camA, "2026-11-24T20:40:00+09:00", EventType.EVENT_TYPE_LOITERING)
                .setLoitering(LoiteringData.newBuilder().setPhase(LoiteringPhase.LOITERING_PHASE_ENDED).setDwellSec(2400f)
                        .setEpisodeId("ep-2e")));
        indexed(started, firstEnd, laterEnd);

        for (String query : List.of("머무는 영상", "거실에서 머무는")) {   // 필터만, 의미
            List<Map<String, Object>> items = (List<Map<String, Object>>) search(alice, Map.of("query", query)).getBody()
                    .get("items");
            assertThat(ids(items)).as(query).containsExactly(firstEnd);
            assertThat(items.get(0)).as(query).containsEntry("phase", "ENDED").containsEntry("dwellSec", 1800.0)
                    .containsEntry("stayStart", Map.of("eventId", started, "occurredAt", "2026-11-24T11:00:00Z"));
        }
    }

    private void place(String eventId, int classId, int relation) {
        jdbc.sql("insert into event_places (event_id, ordinal, class_id, relation) values (:id, 0, :c, :r)")
                .param("id", eventId).param("c", classId).param("r", relation).update();
    }

    // ---------------------------------------------------------------- 6-4 S1 절제(평가 전용)

    private Map<String, Object> ablated(String query, Map<String, ?> ablation) {
        return search(alice, Map.of("query", query, "referenceTime", REF, "ablation", ablation)).getBody();
    }

    /** 절제 표의 신호 열: text 만이면 CLIP 질의를 시작하지도 않고, 고른 이미지 신호만 순위에 들어간다. */
    @Test
    @SuppressWarnings("unchecked")
    void ablationSignalsChooseWhichVectorsAreQueried() throws Exception {
        String plain = save(fall(camA, "2026-11-24T19:00:00+09:00"));
        String pictured = save(fall(camA, "2026-11-24T18:00:00+09:00"));
        indexed(plain, pictured);
        float[] clip = FakeEmbedder.vector("clip:" + "사람이 넘어졌다.", 3);
        qdrantClient.updateVectors(pictured, Map.of(QdrantClient.FRAME, clip, QdrantClient.PERSON, clip));

        int clips = embedder.clipQueryCalls.get();
        List<Map<String, Object>> textOnly = (List<Map<String, Object>>) ablated("바닥에 누운 사람",
                Map.of("signals", List.of("text"))).get("items");
        assertThat(embedder.clipQueryCalls.get()).isEqualTo(clips);                 // CLIP 질의 없음
        assertThat(textOnly).allSatisfy(i -> assertThat(i).containsEntry("matchedBy", List.of("text")));

        List<Map<String, Object>> withFrame = (List<Map<String, Object>>) ablated("바닥에 누운 사람",
                Map.of("signals", List.of("frame", "text"))).get("items");          // 순서 무관
        assertThat(withFrame.get(0)).containsEntry("eventId", pictured).containsEntry("matchedBy", List.of("text", "frame"));

        List<Map<String, Object>> withPerson = (List<Map<String, Object>>) ablated("바닥에 누운 사람",
                Map.of("signals", List.of("text", "person"))).get("items");
        assertThat(withPerson.get(0)).containsEntry("eventId", pictured).containsEntry("matchedBy", List.of("text", "person"));

        List<Map<String, Object>> all = (List<Map<String, Object>>) ablated("바닥에 누운 사람", Map.of()).get("items");
        assertThat(all.get(0)).containsEntry("matchedBy", List.of("text", "frame", "person"));   // 빠진 값 = 운영 동작
    }

    /**
     * 절제 "필터 끔": 해석한 시간 조건으로 거르지 않고 검색어 전체를 임베딩한다(해석기 없는 기준선). 응답의 interpreted 는 해석 결과
     * 그대로. 필터만 질의("어제")도 의미 검색이 된다.
     */
    @Test
    @SuppressWarnings("unchecked")
    void ablationWithoutFiltersEmbedsTheWholeQueryAndIgnoresConditions() throws Exception {
        String yesterday = save(fall(camA, "2026-11-24T19:00:00+09:00"));
        String today = save(fall(camA, "2026-11-25T10:00:00+09:00"));
        indexed(yesterday, today);

        Map<String, Object> body = ablated("어제 바닥에 누운 사람", Map.of("filters", false));

        assertThat(embedder.lastQuery).isEqualTo("어제 바닥에 누운 사람");
        assertThat(ids((List<Map<String, Object>>) body.get("items"))).containsExactlyInAnyOrder(yesterday, today);
        assertThat((Map<String, Object>) body.get("interpreted"))
                .containsEntry("from", "2026-11-24T00:00:00+09:00").containsEntry("text", "바닥에 누운 사람");

        int queries = embedder.queryCalls.get();
        List<Map<String, Object>> filterOnly = (List<Map<String, Object>>) ablated("어제", Map.of("filters", false))
                .get("items");
        assertThat(embedder.queryCalls.get()).isEqualTo(queries + 1);
        assertThat(filterOnly).allSatisfy(i -> assertThat(i.get("score")).isNotNull());

        assertThat(ids((List<Map<String, Object>>) ablated("어제 바닥에 누운 사람", Map.of("filters", true)).get("items")))
                .containsExactly(yesterday);
    }

    /** 절제 "τ′ 끔": 시간 조건이 있어도 τ 로 판정한다. */
    @Test
    void ablationWithoutTheRelaxedThresholdJudgesByTheStrictOne() throws Exception {
        String fall = save(fall(camA, "2026-11-24T19:00:00+09:00"));
        indexed(fall);
        setThresholds(new SearchThresholds(1, 1, 1, new SearchThresholds.Signals(-1, -1, -1)));
        try {
            assertThat(ablated("어제 빨간 우산", Map.of())).containsEntry("noMatch", false);                   // τ′
            assertThat(ablated("어제 빨간 우산", Map.of("relaxedThreshold", false))).containsEntry("noMatch", true);
        } finally {
            setThresholds(SearchThresholds.NONE);
        }
    }

    /**
     * 6-4 T2 보정 입력: 평가 모드 응답의 debug.topCosines = 임계 판정 <b>전</b> 1위의 신호별 cosine. 임계가 noMatch 로 바꿔도 같은 값이
     * 실리고(보정은 τ=−1 로 한 번 돌려 오프라인으로 대입), 필터만 질의는 null(임계 미적용), 후보가 없는 의미 질의는 빈 객체.
     */
    @Test
    @SuppressWarnings("unchecked")
    void evaluationResponsesCarryTheTopCosinesBeforeTheThreshold() throws Exception {
        String fall = save(fall(camA, "2026-11-24T19:00:00+09:00"));
        indexed(fall);

        Map<String, Object> debug = (Map<String, Object>) search(alice, Map.of("query", "빨간 우산")).getBody().get("debug");
        Map<String, Object> top = (Map<String, Object>) debug.get("topCosines");
        assertThat(debug).containsEntry("signals", List.of("text", "frame", "person"));
        assertThat(top).containsKey("text");
        assertThat(((Number) top.get("text")).doubleValue()).isBetween(-1.0, 1.0);

        setThresholds(new SearchThresholds(1, 1, 1, new SearchThresholds.Signals(1, 1, 1)));
        try {
            Map<String, Object> body = search(alice, Map.of("query", "빨간 우산")).getBody();
            assertThat(body).containsEntry("noMatch", true);
            assertThat((Map<String, Object>) body.get("debug")).containsEntry("topCosines", top);
        } finally {
            setThresholds(SearchThresholds.NONE);
        }

        Map<String, Object> filterOnly = search(alice, Map.of("query", "어제", "referenceTime", REF)).getBody();
        assertThat((Map<String, Object>) filterOnly.get("debug")).containsEntry("topCosines", null)
                .containsEntry("signals", null);

        profile(camA, "할머니");                                                   // 이벤트 없는 사람 → 후보 없음
        Map<String, Object> nobody = search(alice, Map.of("query", "할머니 바닥에 누운 사람")).getBody();
        assertThat((Map<String, Object>) nobody.get("debug")).containsEntry("topCosines", Map.of())
                .containsEntry("signals", List.of());
    }

    /** 운영(평가 모드 아님)에서는 debug 필드 자체가 없다 — null 도 아님(운영 응답 모양 무변경). 앱의 JSON 설정으로 직렬화해 확인. */
    @Test
    void theDebugFieldIsAbsentUnlessItIsSet() {
        String production = json.writeValueAsString(new SearchController.SearchResponse("q", null, true, List.of(), null));
        assertThat(production).doesNotContain("debug");
        String evaluation = json.writeValueAsString(new SearchController.SearchResponse("q", null, true, List.of(),
                new SearchController.Debug(Map.of("text", 0.5), List.of("text"))));
        assertThat(evaluation).contains("\"debug\":{\"topCosines\":{\"text\":0.5},\"signals\":[\"text\"]}");
    }

    /** 6-4 S2: 검색 로그의 구간별 소요 — 지나간 구간만 순서대로, 질의 원문 없음. */
    @Test
    void theSearchLogBreaksTheLatencyDownByStage(CapturedOutput output) throws Exception {
        String fall = save(fall(camA, "2026-11-24T19:00:00+09:00"));
        indexed(fall);

        search(alice, Map.of("query", "바닥에 누운 사람"));
        String semantic = lastSearchLog(output);
        assertThat(semantic).containsPattern(
                "stages=names:[0-9.]+,parse:[0-9.]+,gate:[0-9.]+,embed:[0-9.]+,clip:[0-9.]+,qdrant:[0-9.]+,present:[0-9.]+ took=")
                .doesNotContain("누운");

        search(alice, Map.of("query", "어제", "referenceTime", REF));
        assertThat(lastSearchLog(output)).containsPattern("stages=names:[0-9.]+,parse:[0-9.]+,list:[0-9.]+ took=");

        search(alice, Map.of("query", "바닥에 누운 사람", "referenceTime", REF, "ablation", Map.of("signals", List.of("text"))));
        assertThat(lastSearchLog(output)).contains("ablation=text stages=").doesNotContain("clip:");
    }

    private static String lastSearchLog(CapturedOutput output) {
        String[] lines = output.getOut().split("\n");
        for (int i = lines.length - 1; i >= 0; i--) {
            if (lines[i].contains("search: length=")) {
                return lines[i];
            }
        }
        throw new AssertionError("no search log line");
    }

    /** 틀린 절제 값은 400 — 신호 이름·text 누락·빈 목록·모양이 틀린 JSON. 메시지에 검색어 없음. */
    @Test
    void invalidAblationsAre400() {
        String secret = "비밀스러운 검색어";
        for (Object ablation : List.<Object>of(Map.of("signals", List.of()), Map.of("signals", List.of("frame")),
                Map.of("signals", List.of("text", "colour")), Map.of("signals", "text"), "text",
                Map.of("signals", java.util.Arrays.asList("text", null)))) {
            ResponseEntity<Map> res = search(alice, Map.of("query", secret, "ablation", ablation));
            assertThat(res.getStatusCode().value()).as(String.valueOf(ablation)).isEqualTo(400);
            assertThat(String.valueOf(res.getBody())).doesNotContain(secret);
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void clipQueryFailureFallsBackToTextOnly(CapturedOutput output) throws Exception {
        String pictured = save(fall(camA, "2026-11-24T18:00:00+09:00"));
        indexed(pictured);
        qdrantClient.updateVectors(pictured, Map.of(QdrantClient.FRAME, FakeEmbedder.vector("clip:사람이 넘어졌다.", 3)));
        embedder.clipDown = new RagDependencyException("embedding", "embed-clip-text", 503);
        try {
            ResponseEntity<Map> res = search(alice, Map.of("query", "바닥에 누운 사람"));

            assertThat(res.getStatusCode().value()).isEqualTo(200);                // 이미지 신호 때문에 검색을 막지 않는다
            List<Map<String, Object>> items = (List<Map<String, Object>>) res.getBody().get("items");
            assertThat(items).singleElement().satisfies(i -> assertThat(i).containsEntry("eventId", pictured)
                    .containsEntry("matchedBy", List.of("text")));
            // 평가 응답이 degrade 를 드러낸다 — 보정 스크립트가 이 질의를 입력에서 거른다
            assertThat((Map<String, Object>) res.getBody().get("debug")).containsEntry("signals", List.of("text"));
            assertThat(output).contains("image search signals unavailable").doesNotContain("누운");
        } finally {
            embedder.clipDown = null;
        }
        search(alice, Map.of("query", "바닥에 누운 사람"));
        assertThat(output).contains("image search signals recovered");
    }

    /** 리뷰 S5: 세 신호 batch 를 Qdrant 가 거부(CLIP 질의 차원 ≠ 컬렉션)하면 텍스트만으로 다시 물어 200. */
    @Test
    @SuppressWarnings("unchecked")
    void aRejectedImageQueryFallsBackToTextOnly(CapturedOutput output) throws Exception {
        String fall = save(fall(camA, "2026-11-24T18:00:00+09:00"));
        indexed(fall);
        embedder.clipQueryDim = 5;                                                 // 컬렉션 frame·person 은 3
        try {
            ResponseEntity<Map> res = search(alice, Map.of("query", "바닥에 누운 사람"));

            assertThat(res.getStatusCode().value()).isEqualTo(200);
            List<Map<String, Object>> items = (List<Map<String, Object>>) res.getBody().get("items");
            assertThat(items).extracting(i -> i.get("eventId")).contains(fall);
            assertThat(items).allSatisfy(i -> assertThat(i).containsEntry("matchedBy", List.of("text")));
            assertThat(output).contains("image signals rejected by qdrant").doesNotContain("누운");
        } finally {
            embedder.clipQueryDim = 3;
        }
        search(alice, Map.of("query", "바닥에 누운 사람"));
        assertThat(output).contains("image search signals recovered");
    }

    /** 리뷰 S6: CLIP 질의가 늦으면 요청 시작부터 상한까지만 기다리고 텍스트만으로. */
    @Test
    @SuppressWarnings("unchecked")
    void aSlowImageQueryIsNotWaitedForBeyondTheDeadline(CapturedOutput output) throws Exception {
        String fall = save(fall(camA, "2026-11-24T18:00:00+09:00"));
        indexed(fall);
        embedder.clipDelayMs = SearchService.CLIP_QUERY_WAIT_MS + 1500;
        try {
            long t0 = System.nanoTime();
            ResponseEntity<Map> res = search(alice, Map.of("query", "바닥에 누운 사람"));
            long tookMs = (System.nanoTime() - t0) / 1_000_000;

            assertThat(res.getStatusCode().value()).isEqualTo(200);
            assertThat(tookMs).isLessThan(SearchService.CLIP_QUERY_WAIT_MS + 1000);
            List<Map<String, Object>> items = (List<Map<String, Object>>) res.getBody().get("items");
            assertThat(items).allSatisfy(i -> assertThat(i).containsEntry("matchedBy", List.of("text")));
            assertThat(output).contains("did not finish within");
        } finally {
            embedder.clipDelayMs = 0;
        }
    }

    /** 격리 음성: 남의 카메라 이벤트는 frame·person 신호가 질의와 똑같아도 나오지 않는다(세 신호 모두 같은 카메라 필터). */
    @Test
    @SuppressWarnings("unchecked")
    void imageSignalsAreIsolatedByCameraToo() throws Exception {
        String mine = save(fall(camA, "2026-11-24T18:00:00+09:00"));
        String bobs = save(transit(camB, "2026-11-24T19:00:00+09:00"));
        indexed(mine, bobs);
        float[] clip = FakeEmbedder.vector("clip:사람이 넘어졌다.", 3);
        qdrantClient.updateVectors(bobs, Map.of(QdrantClient.FRAME, clip, QdrantClient.PERSON, clip));

        List<Map<String, Object>> items = (List<Map<String, Object>>) search(alice, Map.of("query", "바닥에 누운 사람"))
                .getBody().get("items");

        assertThat(ids(items)).contains(mine).doesNotContain(bobs);
    }

    @Test
    void fuseCountsEverySignalItWasGivenIncludingPersonAndEmptyOnes() {
        List<SearchService.Ranked> fused = SearchService.fuse(List.of("text", "frame", "person"), List.of(
                List.of(new QdrantClient.ScoredPoint("a", 0.9, "a")),
                List.of(),                                                                // 이미지 벡터가 아무도 없음
                List.of(new QdrantClient.ScoredPoint("b", 0.4, "b"), new QdrantClient.ScoredPoint("a", 0.3, "a"))));

        assertThat(fused).extracting(SearchService.Ranked::eventId).containsExactly("a", "b");
        assertThat(fused.get(0).matchedBy()).containsExactly("text", "person");
        assertThat(fused.get(0).score()).isEqualTo(1.0 / 61 + 1.0 / 62, org.assertj.core.data.Offset.offset(1e-12));
        assertThat(fused.get(1).matchedBy()).containsExactly("person");
    }

    @Test
    void statusIsEnabledForUsersRegardlessOfTheIndexerAndForbiddenToTheAdmin() {
        String admin = (String) http.post().uri("/api/auth/login").contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("username", "admin", "password", ADMIN_PASSWORD)).retrieve().toEntity(Map.class)
                .getBody().get("access_token");

        ResponseEntity<Map> ok = status(alice);
        assertThat(ok.getStatusCode().value()).isEqualTo(200);
        // 인덱서 상태는 응답 계약에 없다 — 상태로 검색을 막지 않는다(2절 22번)
        assertThat(ok.getBody()).containsExactlyEntriesOf(Map.of("enabled", true));

        // 의존 서비스가 죽어도 상태 조회는 그대로(임베딩·Qdrant 를 부르지 않는다)
        embedder.down = new RagDependencyException("embedding", "embed-text", Reason.IO, "ResourceAccessException");
        try {
            assertThat(status(alice).getBody()).containsEntry("enabled", true);
        } finally {
            embedder.down = null;
        }

        assertThat(http.get().uri("/api/search/status").retrieve().toBodilessEntity().getStatusCode().value())
                .isEqualTo(401);
        assertThat(status(admin).getStatusCode().value()).isEqualTo(403);
    }

    private ResponseEntity<Map> status(String token) {
        return http.get().uri("/api/search/status").header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                .retrieve().toEntity(Map.class);
    }

    @Test
    void fuseAndFoldKeepTheBestRankPerEpisode() {
        List<SearchService.Ranked> fused = SearchService.fuse(List.of("text", "frame"), List.of(
                List.of(new QdrantClient.ScoredPoint("a", 0.9, "ep"), new QdrantClient.ScoredPoint("b", 0.8, "b")),
                List.of(new QdrantClient.ScoredPoint("b", 0.7, "b"), new QdrantClient.ScoredPoint("c", 0.6, "ep"))));
        assertThat(fused).extracting(SearchService.Ranked::eventId).containsExactly("b", "a", "c");   // b 는 두 신호
        assertThat(fused.get(0).score()).isEqualTo(1.0 / 62 + 1.0 / 61, org.assertj.core.data.Offset.offset(1e-12));
        assertThat(fused.get(0).matchedBy()).containsExactly("text", "frame");
        assertThat(SearchService.fold(fused)).extracting(SearchService.Ranked::eventId).containsExactly("b", "a");
    }

    // ---------------------------------------------------------------- helpers

    /** 클라이언트에 없는 조작(alias 삭제)을 Qdrant REST 로 직접. */
    private static void rawQdrant(String actionsJson) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create("http://" + QDRANT.getHost() + ":" + QDRANT.getMappedPort(6333)
                        + "/collections/aliases"))
                .header("api-key", QdrantClientTests.KEY).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(actionsJson)).build();
        HttpResponse<String> res = HttpClient.newHttpClient().send(req, HttpResponse.BodyHandlers.ofString());
        assertThat(res.statusCode()).isEqualTo(200);
    }

    private ResponseEntity<Map> search(String token, Map<String, Object> body) {
        return http.post().uri("/api/search").header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                .contentType(MediaType.APPLICATION_JSON).body(body).retrieve().toEntity(Map.class);
    }

    private static void assertBadRequest(ResponseEntity<Map> res, String detailPart) {
        assertThat(res.getStatusCode().value()).isEqualTo(400);
        if (detailPart != null) {
            assertThat((String) res.getBody().get("detail")).contains(detailPart).doesNotContain("엄마비밀");
        }
    }

    private static void assertUnavailable(ResponseEntity<Map> res, String type) {
        assertThat(res.getStatusCode().value()).isEqualTo(503);
        assertThat(res.getBody()).containsEntry("type", type).containsEntry("status", 503);
        assertThat(res.getHeaders().getFirst("Retry-After")).isNull();   // 장애·꺼짐에는 언제 회복할지 모른다 — BUSY 만 Retry-After
    }

    /** 워커를 깨워 이 이벤트들이 인덱싱될 때까지 기다린다. */
    private void indexed(String... eventIds) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (System.nanoTime() < deadline) {
            int done = jdbc.sql("select count(*) from event_index where event_id in (:ids) and text_indexed_at is not null")
                    .param("ids", List.of(eventIds)).query(Integer.class).single();
            if (done == eventIds.length) {
                return;
            }
            worker.wake();
            Thread.sleep(50);
        }
        throw new AssertionError("events were not indexed in time");
    }

    private String save(EventDTO.Builder dto) {
        EventDTO built = dto.build();
        assertThat(events.saveIfAbsent(EventMapper.toRecord(built))).isTrue();
        return built.getEventId();
    }

    private static EventDTO.Builder base(String camera, String at, EventType type) {
        return EventDTO.newBuilder().setEventId("e-" + UUID.randomUUID()).setCameraId(camera).setType(type)
                .setTrackId(3).setClassId(0).setWallTimeUnixMs(OffsetDateTime.parse(at).toInstant().toEpochMilli());
    }

    private static EventDTO.Builder fall(String camera, String at) {
        return base(camera, at, EventType.EVENT_TYPE_FALL).setFall(FallData.newBuilder().setAspectAfter(0.5f));
    }

    private static EventDTO.Builder transit(String camera, String at) {
        return base(camera, at, EventType.EVENT_TYPE_TRANSIT)
                .setTransit(TransitData.newBuilder().setEnd(TransitEnd.TRANSIT_END_SETTLED));
    }

    private static EventDTO.Builder loitering(String camera, String at, LoiteringPhase phase, String episode) {
        return base(camera, at, EventType.EVENT_TYPE_LOITERING).setLoitering(LoiteringData.newBuilder()
                .setPhase(phase).setDwellSec(phase == LoiteringPhase.LOITERING_PHASE_ENDED ? 1800f : 60f)
                .setEpisodeId(episode));
    }

    /** 등록 프로필(이름) — id 반환. */
    private String profile(String camera, String name) {
        String id = "p-" + UUID.randomUUID();
        jdbc.sql("insert into profiles (profile_id, camera_id, name) values (:id, :camera, :name)")
                .param("id", id).param("camera", camera).param("name", name).update();
        return id;
    }

    /** 엣지 로컬 id 의 감지(UnknownDetected) — 그 시각부터 그 로컬 id 는 profileId 의 사람(as-of). */
    private String detection(String camera, String localId, String at, String profileId) {
        String eventId = save(base(camera, at, EventType.EVENT_TYPE_UNKNOWN_DETECTED).setProfileId(localId));
        jdbc.sql("""
                        insert into unknowns (event_id, camera_id, local_id, detected_at, profile_id, snapshot_status)
                        values (:id, :camera, :local, :at, :profile, 'absent')
                        """)
                .param("id", eventId).param("camera", camera).param("local", localId)
                .param("at", OffsetDateTime.parse(at)).param("profile", profileId).update();
        return eventId;
    }

    private static List<Object> ids(List<Map<String, Object>> items) {
        return items.stream().map(i -> i.get("eventId")).toList();
    }

    private String newUser() {
        String name = "u" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        assertThat(http.post().uri("/api/auth/signup").contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("username", name, "password", PASSWORD, "privacyConsent", true))
                .retrieve().toBodilessEntity().getStatusCode().value()).isEqualTo(201);
        return name;
    }

    private String login(String username) {
        ResponseEntity<Map> res = http.post().uri("/api/auth/login").contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("username", username, "password", PASSWORD)).retrieve().toEntity(Map.class);
        assertThat(res.getStatusCode().value()).isEqualTo(200);
        return (String) res.getBody().get("access_token");
    }

    private void own(String username, String cameraId) {
        jdbc.sql("""
                        insert into cameras (camera_id, secret_hash, owner_id, claimed_at)
                        values (:camera, '{noop}unused', (select id from users where username = :user), now())
                        """)
                .param("camera", cameraId).param("user", username).update();
    }

    private static String cookieValue(ResponseEntity<?> res, String name) {
        String c = res.getHeaders().getOrEmpty(HttpHeaders.SET_COOKIE).stream()
                .filter(s -> s.startsWith(name + "=")).findFirst()
                .orElseThrow(() -> new AssertionError("no Set-Cookie " + name));
        int semi = c.indexOf(';');
        return c.substring(name.length() + 1, semi < 0 ? c.length() : semi);
    }
}
