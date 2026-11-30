package com.spatialcam.server.search;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.qdrant.QdrantContainer;

import com.spatialcam.edge.event.v1.EventDTO;
import com.spatialcam.edge.event.v1.EventType;
import com.spatialcam.edge.event.v1.FallData;
import com.spatialcam.edge.event.v1.LoiteringData;
import com.spatialcam.edge.event.v1.LoiteringPhase;
import com.spatialcam.edge.event.v1.TransitData;
import com.spatialcam.edge.event.v1.TransitEnd;
import com.spatialcam.server.TestcontainersConfiguration;
import com.spatialcam.server.event.EventMapper;
import com.spatialcam.server.event.EventRecorded;
import com.spatialcam.server.event.JdbcEventStore;
import com.spatialcam.server.search.IndexingWorker.Cycle;
import com.spatialcam.server.search.QdrantClient.CollectionInfo;
import com.spatialcam.server.search.QdrantClient.IndexPoint;
import com.spatialcam.server.search.QdrantClient.ScoredPoint;
import com.spatialcam.server.search.QdrantClient.SearchFilter;
import com.spatialcam.server.search.QdrantClient.StoredPoint;
import com.spatialcam.server.search.QdrantClient.VectorQuery;
import com.spatialcam.server.search.RagDependencyException.Reason;

/**
 * 인덱싱 워커: 실제 Postgres(테스트마다 새 스키마) + 실제 Qdrant(테스트마다 새 alias) + 해시 기반 가짜 임베더.
 * 사이클은 {@link IndexingWorker#cycle()} 을 직접 불러 결정적으로 진행하고(시계도 가짜), 단일 스레드 계약만 실제 executor 로 본다.
 * 실패 분류(사용자 결정: 재시도 최대 5번 — 장애는 세지 않는다)를 시나리오로 고정한다.
 */
@Import(TestcontainersConfiguration.class)
@SpringBootTest(properties = "spring.grpc.server.port=0")
@Testcontainers
class IndexingWorkerTests {

    @Container
    static final QdrantContainer QDRANT = new QdrantContainer(QdrantClientTests.IMAGE).withApiKey(QdrantClientTests.KEY);

    static final String CAMERA = "cam-w";
    static final Instant T0 = Instant.parse("2026-11-20T12:00:00Z");
    static final Duration RETRY_BASE = Duration.ofSeconds(5);
    static final Duration RETRY_MAX = Duration.ofMinutes(10);

    @Autowired
    PostgreSQLContainer postgres;

    String schema;
    JdbcClient db;
    JdbcEventStore events;
    JdbcEventIndexStore ledger;
    FakeEmbedder embedder;
    FlakyQdrant qdrant;
    MutableClock clock;
    RagStatus status;
    IndexingWorker worker;

    @BeforeEach
    void setUp() {
        schema = "evw_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        Flyway.configure().dataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())
                .schemas(schema).locations("classpath:db/migration").load().migrate();
        DriverManagerDataSource ds = new DriverManagerDataSource(postgres.getJdbcUrl(), postgres.getUsername(),
                postgres.getPassword());
        ds.setSchema(schema);
        db = JdbcClient.create(ds);
        events = new JdbcEventStore(db);
        ledger = new JdbcEventIndexStore(db);
        embedder = new FakeEmbedder();
        String alias = "w" + UUID.randomUUID().toString().replace("-", "").substring(0, 10);
        URI url = URI.create("http://" + QDRANT.getHost() + ":" + QDRANT.getMappedPort(6333));
        qdrant = new FlakyQdrant(QdrantClient.create(new RagProperties.Qdrant(url, QdrantClientTests.KEY, alias,
                Duration.ofSeconds(2), Duration.ofSeconds(10))));
        clock = new MutableClock(T0);
        status = new RagStatus();
        worker = newWorker(Duration.ofMinutes(5));   // sweep 은 쓰지 않는다 (cycle 직접 호출)
    }

    @AfterEach
    void tearDown() {
        worker.stop();
        db.sql("drop schema if exists " + schema + " cascade").update();
    }

    // ---------------------------------------------------------------- 정상 경로

    @Test
    void firstReadyCreatesTheCollectionAndIndexesTextOnlyForIndexableTypes() {
        String fall = save(fall("unknown-1"));
        String loiter = save(loitering("cam-w-ep1"));
        save(base(EventType.EVENT_TYPE_UNKNOWN_DETECTED));          // 정체성 이벤트 — 인덱싱 대상 아님

        assertThat(worker.cycle()).isEqualTo(Cycle.WORKED);

        assertThat(status.state()).isEqualTo(RagStatus.State.READY);
        assertThat(qdrant.aliasTarget()).contains(qdrant.alias() + "_v1");
        assertThat(qdrant.collection(qdrant.alias() + "_v1").orElseThrow().vectorSizes())
                .isEqualTo(Map.of("text", 4, "frame", 3, "person", 3));
        assertThat(pointCount()).isEqualTo(2);
        assertThat(indexedCount()).isEqualTo(2);
        assertThat(embedder.passageCalls.get()).isEqualTo(1);       // 한 배치
        StoredPoint p = qdrant.retrieve(loiter).orElseThrow();
        assertThat(p.payload()).containsEntry("episode_key", "cam-w-ep1").containsEntry("camera_id", CAMERA);
        assertThat(p.vectors()).containsOnlyKeys("text");           // 6-1: 이미지 벡터 없음
        assertThat(ledgerRow(fall)).containsEntry("text_model", "fake-text").containsEntry("attempts", 0);

        assertThat(worker.cycle()).isEqualTo(Cycle.IDLE);
        assertThat(embedder.passageCalls.get()).isEqualTo(1);
    }

    @Test
    void reindexingKeepsOnePointPerEventAndSkipsUnchangedSentences() {
        String a = save(fall("unknown-1"));
        String b = save(transit());
        worker.cycle();

        tagEdited(a);                                               // 6-3 흉내: 문장(수정본 테이블 없음)은 그대로
        tagEdited(b);
        assertThat(worker.cycle()).isEqualTo(Cycle.WORKED);
        assertThat(embedder.passageCalls.get()).isEqualTo(1);       // hash 가 같아 재임베딩 생략
        assertThat(indexedCount()).isEqualTo(2);

        db.sql("update event_index set text_hash = 'stale', text_indexed_at = null where event_id = :id")
                .param("id", a).update();                           // 문장이 바뀐 경우 → update_vectors
        assertThat(worker.cycle()).isEqualTo(Cycle.WORKED);
        assertThat(embedder.passageCalls.get()).isEqualTo(2);
        assertThat(pointCount()).isEqualTo(2);                      // 같은 포인트(UUIDv5)
        assertThat(ledgerRow(a).get("text_hash")).isNotEqualTo("stale");
    }

    @Test
    void pointMissingFromQdrantIsRecreatedWithoutCountingAFailure() {
        String a = save(fall("unknown-1"));
        worker.cycle();
        qdrant.delete(a);                                            // Qdrant 쪽에서 사라짐(볼륨 유실 등)
        db.sql("update event_index set text_hash = 'stale', text_indexed_at = null where event_id = :id")
                .param("id", a).update();

        assertThat(worker.cycle()).isEqualTo(Cycle.WORKED);          // update_vectors 404 → resetPoint → upsert

        assertThat(qdrant.retrieve(a)).isPresent();
        assertThat(ledgerRow(a)).containsEntry("attempts", 0).containsEntry("last_error", null);
        assertThat(ledgerRow(a).get("text_indexed_at")).isNotNull();
    }

    @Test
    void tagEditedWhileIndexingIsNotOverwritten() {
        String a = save(fall("unknown-1"));
        qdrant.beforeWrite = id -> {
            qdrant.beforeWrite = null;
            tagEdited(id);                                           // 렌더링 뒤, 기록 전에 태그가 고쳐짐 → 세대 1
        };

        worker.cycle();
        assertThat(ledgerRow(a)).containsEntry("text_indexed_at", null).containsEntry("text_generation", 1L);

        assertThat(worker.cycle()).isEqualTo(Cycle.WORKED);          // 새 세대로 다시
        assertThat(ledgerRow(a).get("text_indexed_at")).isNotNull();
        assertThat(pointCount()).isEqualTo(1);
    }

    // ---------------------------------------------------------------- 의존 서비스 장애: 세지 않는다

    @Test
    void embeddingNotReadyOrUnreachableBacksOffTheWholeWorker() {
        save(fall("unknown-1"));
        embedder.ready = false;                                      // 모델 로드 중

        assertThat(worker.cycle()).isEqualTo(Cycle.NOT_READY);
        assertThat(status.state()).isEqualTo(RagStatus.State.STARTING);
        assertThat(qdrant.aliasTarget()).isEmpty();                  // 준비 전엔 컬렉션을 만들지 않는다
        assertThat(worker.pausedUntil()).isEqualTo(T0.plus(RETRY_BASE));
        assertThat(worker.cycle()).isEqualTo(Cycle.PAUSED);

        embedder.down = io();                                        // 아예 연결 안 됨
        clock.advance(RETRY_BASE);
        assertThat(worker.cycle()).isEqualTo(Cycle.NOT_READY);
        assertThat(worker.pausedUntil()).isEqualTo(clock.instant().plus(RETRY_BASE.multipliedBy(2)));   // 지수

        embedder.down = null;
        embedder.ready = true;
        clock.advance(RETRY_BASE.multipliedBy(2));
        assertThat(worker.cycle()).isEqualTo(Cycle.WORKED);
        assertThat(indexedCount()).isEqualTo(1);
        assertThat(maxAttempts()).isZero();
    }

    @Test
    void outageAfterReadyDoesNotCountAgainstEvents() {
        save(fall("unknown-1"));
        worker.cycle();
        String later = save(transit());

        for (RagDependencyException outage : List.of(io(), http("embedding", 503), http("embedding", 502),
                http("embedding", 429))) {
            embedder.down = outage;
            clock.advance(RETRY_MAX);
            assertThat(worker.cycle()).as(outage.getMessage()).isEqualTo(Cycle.DEPENDENCY_DOWN);
        }
        assertThat(ledgerRows(later)).isEmpty();                     // attempts 를 올리지 않았다 — 행조차 없음

        embedder.down = null;
        clock.advance(RETRY_MAX);
        assertThat(worker.cycle()).isEqualTo(Cycle.WORKED);
        assertThat(indexedCount()).isEqualTo(2);
    }

    @Test
    void qdrantOutageDoesNotCountAgainstEvents() {
        String a = save(fall("unknown-1"));
        worker.cycle();                                              // READY
        String b = save(transit());
        qdrant.failAll = io();

        clock.advance(RETRY_MAX);
        assertThat(worker.cycle()).isEqualTo(Cycle.DEPENDENCY_DOWN);
        qdrant.failAll = http("qdrant", 503);
        clock.advance(RETRY_MAX);
        assertThat(worker.cycle()).isEqualTo(Cycle.DEPENDENCY_DOWN);
        assertThat(ledgerRows(b)).isEmpty();

        qdrant.failAll = null;
        clock.advance(RETRY_MAX);
        assertThat(worker.cycle()).isEqualTo(Cycle.WORKED);
        assertThat(ledgerRow(b).get("text_indexed_at")).isNotNull();
        assertThat(ledgerRow(a)).containsEntry("attempts", 0);
    }

    @Test
    void missingCollectionReinitializes() {
        save(fall("unknown-1"));
        worker.cycle();
        save(transit());
        qdrant.failAll = http("qdrant", 404);                        // 컬렉션·alias 가 없어졌다는 응답

        clock.advance(RETRY_MAX);
        assertThat(worker.cycle()).isEqualTo(Cycle.DEPENDENCY_DOWN);
        assertThat(status.state()).isEqualTo(RagStatus.State.STARTING);

        qdrant.failAll = null;
        clock.advance(RETRY_MAX);
        assertThat(worker.cycle()).isEqualTo(Cycle.WORKED);          // health·alias 확인부터 다시
        assertThat(status.state()).isEqualTo(RagStatus.State.READY);
        assertThat(maxAttempts()).isZero();
    }

    // ---------------------------------------------------------------- 이벤트 고유 실패: 5번이면 포기

    @Test
    void rejectedInputIsRetriedFiveTimesThenGivenUpAndCanBeRevived() {
        String poison = save(fall("unknown-1"));                     // "…넘어졌다." 를 임베딩 서비스가 거부(422)
        String good = save(transit());
        embedder.failWhen.put("넘어졌다", http("embedding", 422));

        assertThat(worker.cycle()).isEqualTo(Cycle.WORKED);          // 배치 422 → 한 건씩 → 범인만 실패
        assertThat(ledgerRow(good).get("text_indexed_at")).isNotNull();
        assertThat(ledgerRow(poison)).containsEntry("attempts", 1)
                .containsEntry("last_error", "embedding embed-text failed: HTTP 422");

        for (int i = 2; i <= 5; i++) {
            clock.advance(RETRY_MAX);
            worker.cycle();
            assertThat(ledgerRow(poison)).containsEntry("attempts", i);
        }
        int calls = embedder.passageCalls.get();
        clock.advance(RETRY_MAX);
        assertThat(worker.cycle()).isEqualTo(Cycle.IDLE);            // 포기 — 더 시도하지 않는다
        assertThat(embedder.passageCalls.get()).isEqualTo(calls);

        // 복구 경로: resetPoint(또는 6-3 태그 수정)가 attempts 를 0 으로
        embedder.failWhen.clear();
        ledger.resetPoint(poison);
        assertThat(worker.cycle()).isEqualTo(Cycle.WORKED);
        assertThat(ledgerRow(poison).get("text_indexed_at")).isNotNull();
    }

    @Test
    void eventBackoffGrowsPerAttempt() {
        String poison = save(fall("unknown-1"));
        embedder.failWhen.put("넘어졌다", http("embedding", 400));

        worker.cycle();
        assertThat(nextAttempt(poison)).isEqualTo(T0.plus(RETRY_BASE));            // 1번째: base
        clock.advance(RETRY_BASE);
        worker.cycle();
        assertThat(nextAttempt(poison)).isEqualTo(clock.instant().plus(RETRY_BASE.multipliedBy(2)));
        assertThat(worker.pausedUntil()).isEqualTo(Instant.MIN);                    // 워커 전체는 쉬지 않는다
    }

    @Test
    void http500CountsOnlyWhenOtherEventsSucceedInTheSameCycle() {
        String poison = save(fall("unknown-1"));
        String good = save(transit());
        embedder.failWhen.put("넘어졌다", http("embedding", 500));    // 이 문장만 서비스를 깨뜨림

        assertThat(worker.cycle()).isEqualTo(Cycle.WORKED);
        assertThat(ledgerRow(poison)).containsEntry("attempts", 1);  // 다른 이벤트가 성공 → 이 이벤트 탓
        assertThat(ledgerRow(good).get("text_indexed_at")).isNotNull();

        // 모두 500 이면 서비스 장애로 본다 — 세지 않는다
        String c = save(loitering("cam-w-ep2"));
        embedder.failWhen.put("다.", http("embedding", 500));
        clock.advance(RETRY_MAX);
        assertThat(worker.cycle()).isEqualTo(Cycle.DEPENDENCY_DOWN);
        assertThat(ledgerRow(poison)).containsEntry("attempts", 1);
        assertThat(ledgerRows(c)).isEmpty();
    }

    @Test
    void qdrantRejectingOneEventCountsOnlyForThatEvent() {
        String bad = save(fall("unknown-1"));
        String ok = save(transit());
        String flaky = save(loitering("cam-w-ep3"));
        qdrant.failFor.put(bad, http("qdrant", 400));
        qdrant.failFor.put(flaky, http("qdrant", 500));

        assertThat(worker.cycle()).isEqualTo(Cycle.WORKED);

        assertThat(ledgerRow(bad)).containsEntry("attempts", 1).containsEntry("last_error", "qdrant upsert failed: HTTP 400");
        assertThat(ledgerRow(flaky)).containsEntry("attempts", 1);   // 500 이지만 같은 사이클에 ok 가 성공
        assertThat(ledgerRow(ok).get("text_indexed_at")).isNotNull();
    }

    @Test
    void unreadableEmbeddingResponseIsTheEventsFault() {
        String a = save(fall("unknown-1"));
        embedder.failWhen.put("넘어졌다",
                new RagDependencyException("embedding", "embed-text", Reason.MALFORMED, "malformed response"));

        worker.cycle();

        assertThat(ledgerRow(a)).containsEntry("attempts", 1)
                .containsEntry("last_error", "embedding embed-text failed: malformed response");
    }

    // ---------------------------------------------------------------- 결정 A: 차원 불일치 → RAG 만 끈다

    @Test
    void dimensionMismatchWithTheCollectionDisablesRagOnly() {
        save(fall("unknown-1"));
        String existing = qdrant.alias() + "_v1";
        qdrant.createCollection(existing, Map.of("text", 8, "frame", 3, "person", 3));   // 예전 모델로 만든 컬렉션
        qdrant.pointAliasTo(existing);

        assertThat(worker.cycle()).isEqualTo(Cycle.DISABLED);

        assertThat(status.state()).isEqualTo(RagStatus.State.DISABLED);
        assertThat(status.disabledReason()).contains("differ");
        assertThat(embedder.passageCalls.get()).isZero();
        clock.advance(RETRY_MAX);
        assertThat(worker.cycle()).isEqualTo(Cycle.DISABLED);        // 재시작·재구축 전까지 그대로
        assertThat(pointCount()).isZero();
    }

    @Test
    void embeddingModelChangingDimensionsAtRuntimeDisablesRag() {
        save(fall("unknown-1"));
        worker.cycle();
        save(transit());
        embedder.textDim = 8;                                        // 실행 중 모델 교체

        clock.advance(RETRY_MAX);
        assertThat(worker.cycle()).isEqualTo(Cycle.DISABLED);
        assertThat(status.disabledReason()).contains("dim changed");
        assertThat(maxAttempts()).isZero();                          // 이벤트 탓으로 세지 않는다
    }

    // ---------------------------------------------------------------- 단일 스레드 계약

    @Test
    void allWorkRunsOnTheSingleWorkerThreadEvenUnderConcurrentWakes() throws Exception {
        for (int i = 0; i < 12; i++) {
            save(i % 2 == 0 ? fall("unknown-" + i) : transit());
        }
        embedder.delayMs = 3;                                        // 겹칠 기회를 만든다
        worker = newWorker(Duration.ofMillis(20));
        worker.start();

        ExecutorService callers = Executors.newFixedThreadPool(8);
        CountDownLatch go = new CountDownLatch(1);
        for (int t = 0; t < 8; t++) {
            callers.submit(() -> {
                go.await();
                for (int i = 0; i < 100; i++) {
                    worker.on(new EventRecorded("x", CAMERA, 2));    // AFTER_COMMIT 알림 = 깨우기만
                    worker.wake();
                }
                return null;
            });
        }
        go.countDown();
        callers.shutdown();
        assertThat(callers.awaitTermination(10, TimeUnit.SECONDS)).isTrue();

        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (indexedCount() < 12 && System.nanoTime() < deadline) {
            Thread.sleep(50);
        }
        worker.stop();

        assertThat(indexedCount()).isEqualTo(12);
        assertThat(embedder.maxInFlight.get()).isEqualTo(1);
        assertThat(embedder.threads).containsExactly(IndexingWorker.THREAD_NAME);
        assertThat(qdrant.threads).containsExactly(IndexingWorker.THREAD_NAME);
    }

    @Test
    void backoffIsExponentialAndCapped() {
        assertThat(worker.backoff(1)).isEqualTo(RETRY_BASE);
        assertThat(worker.backoff(2)).isEqualTo(RETRY_BASE.multipliedBy(2));
        assertThat(worker.backoff(4)).isEqualTo(RETRY_BASE.multipliedBy(8));
        assertThat(worker.backoff(8)).isEqualTo(RETRY_MAX);
        assertThat(worker.backoff(1000)).isEqualTo(RETRY_MAX);
    }

    // ---------------------------------------------------------------- helpers

    private IndexingWorker newWorker(Duration sweep) {
        RagProperties props = new RagProperties(true, false, 5,
                new RagProperties.Embedding(URI.create("http://unused"), Duration.ofSeconds(1), Duration.ofSeconds(1),
                        Duration.ofSeconds(1)),
                new RagProperties.Qdrant(URI.create("http://unused"), null, qdrant.alias(), Duration.ofSeconds(1),
                        Duration.ofSeconds(1)),
                new RagProperties.Indexing(Duration.ZERO, sweep, 32, RETRY_BASE, RETRY_MAX));
        return new IndexingWorker(ledger, new JdbcRenderInputStore(db), new KoreanSentenceRenderer(), embedder, qdrant,
                props, status, clock);
    }

    private String save(EventDTO.Builder dto) {
        EventDTO built = dto.build();
        assertThat(events.saveIfAbsent(EventMapper.toRecord(built))).isTrue();
        return built.getEventId();
    }

    private final AtomicInteger seq = new AtomicInteger();

    private EventDTO.Builder base(EventType type) {
        return EventDTO.newBuilder().setEventId("e-" + UUID.randomUUID()).setCameraId(CAMERA).setType(type)
                .setTrackId(3).setClassId(0)
                .setWallTimeUnixMs(T0.minusSeconds(60 + seq.incrementAndGet()).toEpochMilli());
    }

    private EventDTO.Builder fall(String profileId) {
        return base(EventType.EVENT_TYPE_FALL).setProfileId(profileId).setFall(FallData.newBuilder().setAspectAfter(0.5f));
    }

    private EventDTO.Builder transit() {
        return base(EventType.EVENT_TYPE_TRANSIT).setTransit(TransitData.newBuilder().setEnd(TransitEnd.TRANSIT_END_SETTLED));
    }

    private EventDTO.Builder loitering(String episode) {
        return base(EventType.EVENT_TYPE_LOITERING).setLoitering(LoiteringData.newBuilder()
                .setPhase(LoiteringPhase.LOITERING_PHASE_STARTED).setDwellSec(20f).setEpisodeId(episode));
    }

    /** 6-3 태그 수정 계약(포트 javadoc). */
    private void tagEdited(String eventId) {
        db.sql("""
                        insert into event_index (event_id, text_generation) values (:id, 1)
                        on conflict (event_id) do update set
                            text_indexed_at = null, text_generation = event_index.text_generation + 1,
                            attempts = 0, next_attempt_at = null
                        """).param("id", eventId).update();
    }

    private long pointCount() {
        return qdrant.count(SearchFilter.cameras(Set.of(CAMERA)));
    }

    private int indexedCount() {
        return db.sql("select count(*) from event_index where text_indexed_at is not null").query(Integer.class).single();
    }

    private int maxAttempts() {
        return db.sql("select coalesce(max(attempts), 0) from event_index").query(Integer.class).single();
    }

    private Map<String, Object> ledgerRow(String eventId) {
        return db.sql("select * from event_index where event_id = :id").param("id", eventId).query().singleRow();
    }

    private List<Map<String, Object>> ledgerRows(String eventId) {
        return db.sql("select * from event_index where event_id = :id").param("id", eventId).query().listOfRows();
    }

    private Instant nextAttempt(String eventId) {
        return db.sql("select next_attempt_at from event_index where event_id = :id").param("id", eventId)
                .query(java.time.OffsetDateTime.class).single().toInstant();
    }

    private static RagDependencyException io() {
        return new RagDependencyException("embedding", "embed-text", Reason.IO, "ResourceAccessException");
    }

    private static RagDependencyException http(String service, int status) {
        return new RagDependencyException(service, QdrantClient.SERVICE.equals(service) ? "upsert" : "embed-text", status);
    }

    /** 문장 → 결정적 단위 벡터(sha256). 특정 문구가 들어간 문장은 지정한 예외로 실패시킨다(배치면 배치 전체가 실패). */
    static final class FakeEmbedder extends EmbeddingClient {

        volatile boolean ready = true;
        volatile RagDependencyException down;
        volatile int textDim = 4;
        volatile long delayMs;
        final Map<String, RagDependencyException> failWhen = new ConcurrentHashMap<>();
        final AtomicInteger passageCalls = new AtomicInteger();
        final AtomicInteger inFlight = new AtomicInteger();
        final AtomicInteger maxInFlight = new AtomicInteger();
        final Set<String> threads = ConcurrentHashMap.newKeySet();

        FakeEmbedder() {
            super(null, null);
        }

        @Override
        public Health health() {
            enter();
            try {
                if (down != null) {
                    throw down;
                }
                return ready ? new Health(true, "fake-text", textDim, "fake-clip", 3)
                        : new Health(false, "fake-text", null, "fake-clip", null);
            } finally {
                exit();
            }
        }

        @Override
        public Vectors embedPassages(List<String> sentences) {
            enter();
            try {
                passageCalls.incrementAndGet();
                if (down != null) {
                    throw down;
                }
                for (String s : sentences) {
                    for (Map.Entry<String, RagDependencyException> f : failWhen.entrySet()) {
                        if (s.contains(f.getKey())) {
                            throw f.getValue();
                        }
                    }
                }
                sleep();
                int dim = textDim;
                return new Vectors("fake-text", dim, sentences.stream().map(s -> vector(s, dim)).toList());
            } finally {
                exit();
            }
        }

        static float[] vector(String s, int dim) {
            try {
                byte[] h = MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8));
                float[] v = new float[dim];
                double norm = 0;
                for (int i = 0; i < dim; i++) {
                    v[i] = (h[i] & 0xff) - 127.5f;
                    norm += v[i] * v[i];
                }
                for (int i = 0; i < dim; i++) {
                    v[i] = (float) (v[i] / Math.sqrt(norm));
                }
                return v;
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }

        private void enter() {
            threads.add(Thread.currentThread().getName());
            maxInFlight.accumulateAndGet(inFlight.incrementAndGet(), Math::max);
        }

        private void exit() {
            inFlight.decrementAndGet();
        }

        private void sleep() {
            if (delayMs > 0) {
                try {
                    Thread.sleep(delayMs);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        }
    }

    /** 실제 Qdrant 에 위임하되 쓰기에 장애·거부·끼어들기를 주입한다. */
    static final class FlakyQdrant extends QdrantClient {

        private final QdrantClient delegate;
        volatile RagDependencyException failAll;
        final Map<String, RagDependencyException> failFor = new ConcurrentHashMap<>();
        volatile Consumer<String> beforeWrite;
        final Set<String> threads = ConcurrentHashMap.newKeySet();

        FlakyQdrant(QdrantClient delegate) {
            super(null, delegate.alias());
            this.delegate = delegate;
        }

        private void inject(String eventId) {
            if (failAll != null) {
                throw failAll;
            }
            RagDependencyException e = failFor.get(eventId);
            if (e != null) {
                throw e;
            }
            Consumer<String> hook = beforeWrite;
            if (hook != null) {
                hook.accept(eventId);
            }
        }

        @Override
        public void upsert(IndexPoint point, Map<String, float[]> vectors) {
            threads.add(Thread.currentThread().getName());
            inject(point.eventId());
            delegate.upsert(point, vectors);
        }

        @Override
        public void updateVectors(String eventId, Map<String, float[]> vectors) {
            threads.add(Thread.currentThread().getName());
            inject(eventId);
            delegate.updateVectors(eventId, vectors);
        }

        @Override
        public Optional<String> aliasTarget() {
            return delegate.aliasTarget();
        }

        @Override
        public Optional<CollectionInfo> collection(String name) {
            return delegate.collection(name);
        }

        @Override
        public void createCollection(String name, Map<String, Integer> vectorSizes) {
            delegate.createCollection(name, vectorSizes);
        }

        @Override
        public void pointAliasTo(String collection) {
            delegate.pointAliasTo(collection);
        }

        @Override
        public void delete(String eventId) {
            delegate.delete(eventId);
        }

        @Override
        public Optional<StoredPoint> retrieve(String eventId) {
            return delegate.retrieve(eventId);
        }

        @Override
        public long count(SearchFilter filter) {
            return delegate.count(filter);
        }

        @Override
        public List<List<ScoredPoint>> queryBatch(List<VectorQuery> queries) {
            return delegate.queryBatch(queries);
        }
    }

    static final class MutableClock extends Clock {

        private volatile Instant now;

        MutableClock(Instant start) {
            this.now = start;
        }

        void advance(Duration d) {
            now = now.plus(d);
        }

        @Override
        public Instant instant() {
            return now;
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }
    }
}
