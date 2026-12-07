package com.spatialcam.server.search;

import static org.assertj.core.api.Assertions.assertThat;

import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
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
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.Supplier;

import javax.imageio.ImageIO;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataAccessResourceFailureException;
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
import com.spatialcam.edge.event.v1.Rect;
import com.spatialcam.edge.event.v1.TransitData;
import com.spatialcam.edge.event.v1.TransitEnd;
import com.spatialcam.server.TestcontainersConfiguration;
import com.spatialcam.server.event.EventMapper;
import com.spatialcam.server.event.EventRecorded;
import com.spatialcam.server.event.JdbcEventStore;
import com.spatialcam.server.search.EventIndexStore.Task;
import com.spatialcam.server.search.IndexingWorker.Cycle;
import com.spatialcam.server.search.QdrantClient.CollectionInfo;
import com.spatialcam.server.search.QdrantClient.IndexPoint;
import com.spatialcam.server.search.QdrantClient.ScoredPoint;
import com.spatialcam.server.search.QdrantClient.SearchFilter;
import com.spatialcam.server.search.QdrantClient.StoredPoint;
import com.spatialcam.server.search.QdrantClient.VectorQuery;
import com.spatialcam.server.storage.ObjectStorage;
import com.spatialcam.server.storage.ObjectStorageException;
import com.spatialcam.server.search.RagDependencyException.Reason;

/**
 * 인덱싱 워커: 실제 Postgres(테스트마다 새 스키마) + 실제 Qdrant(테스트마다 새 alias) + 해시 기반 가짜 임베더.
 * 사이클은 {@link IndexingWorker#cycle()} 을 직접 불러 결정적으로 진행하고(시계도 가짜), 단일 스레드 계약만 실제 executor 로 본다.
 * 실패 분류(사용자 결정: 재시도 최대 5번 — 장애는 세지 않는다, 차원 불일치는 장애처럼 쉬다가 연속 5번이면 끈다)를 시나리오로 고정한다.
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
    static final Map<String, Integer> DIMS = Map.of("text", 4, "frame", 3, "person", 3);

    @Autowired
    PostgreSQLContainer postgres;

    String schema;
    JdbcClient db;
    JdbcEventStore events;
    Tracker tracker;
    EventIndexStore ledger;
    RenderInputStore inputs;
    KoreanSentenceRenderer renderer;
    FakeEmbedder embedder;
    FakeStorage storage;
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
        tracker = new Tracker();
        ledger = new TrackedLedger(new JdbcEventIndexStore(db), tracker);
        inputs = new JdbcRenderInputStore(db);
        renderer = new KoreanSentenceRenderer();
        embedder = new FakeEmbedder(tracker);
        storage = new FakeStorage();
        String alias = "w" + UUID.randomUUID().toString().replace("-", "").substring(0, 10);
        qdrant = new FlakyQdrant(QdrantClient.create(new RagProperties.Qdrant(qdrantUrl(), QdrantClientTests.KEY, alias,
                Duration.ofSeconds(2), Duration.ofSeconds(10))), tracker);
        clock = new MutableClock(T0);
        status = new RagStatus();
        worker = newWorker(Duration.ofMinutes(5), 32);   // sweep 은 쓰지 않는다 (cycle 직접 호출)
    }

    @AfterEach
    void tearDown() {
        worker.stop();
        db.sql("drop schema if exists " + schema + " cascade").update();
    }

    // ---------------------------------------------------------------- 정상 경로

    // ---------------------------------------------------------------- 6-3 C 이름 변경 재렌더링

    @Test
    void aRenameReEmbedsOnlyTheSentencesThatChange() {
        String mom = profile("엄마");
        String named = save(fall(mom));
        String nameless = save(fall("unknown-9"));                               // 해석 안 됨 — 문장에 이름 없음
        worker.cycle();
        String hash = (String) ledgerRow(named).get("text_hash");
        float[] text = qdrant.retrieve(named).orElseThrow().vectors().get("text");
        int calls = embedder.passageCalls.get();

        long version = rename(mom, "어머니");
        assertThat(worker.cycle()).isEqualTo(Cycle.WORKED);

        assertThat(ledgerRow(named).get("text_hash")).isNotEqualTo(hash);
        assertThat(qdrant.retrieve(named).orElseThrow().vectors().get("text")).isNotEqualTo(text);
        assertThat(embedder.passageCalls.get()).isEqualTo(calls + 1);           // 바뀐 문장만 재임베딩
        assertThat(profileVersion(named)).isEqualTo(version);
        assertThat(profileVersion(nameless)).isEqualTo(version);                 // 문장이 같으면 version 만
        assertThat(worker.cycle()).isEqualTo(Cycle.IDLE);
    }

    @Test
    void aDeletedPersonsNameLeavesTheSentence() {
        String mom = profile("엄마");
        String named = save(fall(mom));
        worker.cycle();
        String hash = (String) ledgerRow(named).get("text_hash");

        db.sql("update profiles set deleted = true, name = null where profile_id = :id").param("id", mom).update();
        long version = bumpVersion();
        worker.cycle();

        assertThat(ledgerRow(named).get("text_hash")).isNotEqualTo(hash);
        assertThat(profileVersion(named)).isEqualTo(version);
    }

    /**
     * 6-3 D: 설명 수정본 → 그 문장으로 재임베딩(세대 기록). 수정본이 지워지면(사용자 되돌리기는 없다 — 프로필 삭제의 이름 정리 경로)
     * 템플릿으로. 포기한 이벤트도 수정으로 되살아난다.
     */
    @Test
    void aTagOverrideIsEmbeddedAndItsRemovalRestoresTheTemplate() {
        String fall = save(fall("unknown-1"));
        worker.cycle();
        db.sql("insert into event_tag_overrides (event_id, text) values (:id, '할머니가 소파에서 미끄러졌다')")
                .param("id", fall).update();
        ledger.tagEdited(fall);

        assertThat(worker.cycle()).isEqualTo(Cycle.WORKED);
        assertThat(ledgerRow(fall)).containsEntry("text_hash", KoreanSentenceRenderer.hash("할머니가 소파에서 미끄러졌다"))
                .containsEntry("text_generation", 1L);

        db.sql("delete from event_tag_overrides where event_id = :id").param("id", fall).update();
        ledger.tagEdited(fall);
        worker.cycle();
        assertThat(ledgerRow(fall)).containsEntry("text_hash", KoreanSentenceRenderer.hash("등록되지 않은 사람이 넘어졌다."))
                .containsEntry("text_generation", 2L);
    }

    /**
     * 6-3 D 검토 M-1 (ABA): 새 문장 B 를 Qdrant 에 쓴 뒤 장부 기록 전에 다시 A 로 고치면, 다음 사이클은 A 로 다시 임베딩해야 한다.
     * 태그 수정이 text_hash 를 남겼다면 "hash == H(A)" 로 생략돼 description A · 벡터 B 로 굳었다.
     */
    @Test
    void reEditingToAnEarlierSentenceWhileIndexingConvergesToThatSentence() {
        String fall = save(fall("unknown-1"));
        worker.cycle();
        setOverride(fall, "할머니가 소파에서 미끄러졌다");                // A
        tagEdited(fall);
        worker.cycle();
        float[] vectorA = qdrant.retrieve(fall).orElseThrow().vectors().get("text");

        setOverride(fall, "강아지가 소파 위로 뛰어올랐다");               // B
        tagEdited(fall);
        TrackedLedger tracked = (TrackedLedger) ledger;
        tracked.beforeMarkText = id -> {                             // B 를 Qdrant 에 쓴 뒤, 장부 기록 전에 다시 A 로 고침
            tracked.beforeMarkText = null;
            setOverride(id, "할머니가 소파에서 미끄러졌다");
            tagEdited(id);
        };
        worker.cycle();
        assertThat(qdrant.retrieve(fall).orElseThrow().vectors().get("text")).isNotEqualTo(vectorA);   // 지금은 B
        assertThat(ledgerRow(fall)).containsEntry("text_indexed_at", null).containsEntry("text_hash", null);

        assertThat(worker.cycle()).isEqualTo(Cycle.WORKED);
        assertThat(qdrant.retrieve(fall).orElseThrow().vectors().get("text")).isEqualTo(vectorA);      // A 로 수렴
        assertThat(ledgerRow(fall)).containsEntry("text_hash", KoreanSentenceRenderer.hash("할머니가 소파에서 미끄러졌다"))
                .containsEntry("text_generation", 3L);
        assertThat(ledgerRow(fall).get("text_indexed_at")).isNotNull();
        assertThat(worker.cycle()).isEqualTo(Cycle.IDLE);
    }

    /**
     * 재검토 SF-1(6-3 C 부터 있던 ABA 의 프로필 경로): 이름 변경으로 다시 쓴 문장이 Qdrant 에 적용됐는데 응답이 유실되고(워커 쉼),
     * 그 뒤 이름을 되돌리면 다시 렌더링한 문장이 옛 hash 와 같다. 쓰기 전에 hash 를 비워 두었으므로 건너뛰지 않고 옛 문장으로 다시 써서
     * 수렴한다(피드와 벡터가 같은 문장).
     */
    @Test
    void aWriteWhoseResultWasLostIsRedoneEvenIfTheSentenceGoesBack() {
        String mom = profile("엄마");
        String fall = save(fall(mom));
        worker.cycle();
        float[] original = qdrant.retrieve(fall).orElseThrow().vectors().get("text");
        Object originalHash = ledgerRow(fall).get("text_hash");

        rename(mom, "할머니");
        qdrant.afterWrite = id -> {
            qdrant.afterWrite = null;
            throw io();                                                          // 적용됐는데 응답 유실
        };
        assertThat(worker.cycle()).isEqualTo(Cycle.DEPENDENCY_DOWN);
        assertThat(qdrant.retrieve(fall).orElseThrow().vectors().get("text")).isNotEqualTo(original);   // "할머니" 문장
        assertThat(ledgerRow(fall)).containsEntry("text_hash", null).containsEntry("text_indexed_at", null);

        rename(mom, "엄마");                                                    // 되돌림 → 렌더링은 옛 hash 와 같다
        clock.advance(Duration.ofMinutes(11));
        assertThat(worker.cycle()).isEqualTo(Cycle.WORKED);
        assertThat(qdrant.retrieve(fall).orElseThrow().vectors().get("text")).isEqualTo(original);
        assertThat(ledgerRow(fall)).containsEntry("text_hash", originalHash);
        assertThat(worker.cycle()).isEqualTo(Cycle.IDLE);
    }

    /**
     * SF-1 확인 요청: 무효화 직후(Qdrant 쓰기 전) 멈춰도 이미지 벡터가 있는 포인트는 image_indexed_at 으로 계속 "있음" 이라 다음
     * 사이클이 update_vectors 로 간다 — upsert 로 frame 벡터를 지우지 않는다.
     */
    @Test
    void anInvalidatedTextOnAPointWithImagesIsRewrittenWithoutLosingThem() throws IOException {
        worker = imageWorker(true, 8);
        String mom = profile("엄마");
        String fall = save(fall(mom));
        keyframe(fall, jpeg(640, 360));
        worker.cycle();
        float[] frame = qdrant.retrieve(fall).orElseThrow().vectors().get("frame");
        assertThat(frame).isNotNull();

        rename(mom, "할머니");
        qdrant.beforeWrite = id -> {
            throw new RagDependencyException("qdrant", "points", 503);         // 무효화 뒤, 쓰기 전에 멈춤
        };
        assertThat(worker.cycle()).isEqualTo(Cycle.DEPENDENCY_DOWN);
        qdrant.beforeWrite = null;
        assertThat(ledgerRow(fall)).containsEntry("text_hash", null).containsEntry("text_indexed_at", null);
        assertThat(ledgerRow(fall).get("image_indexed_at")).isNotNull();
        assertThat(ledger.due(clock.instant(), 10, 10, 5, true)).singleElement()
                .satisfies(task -> assertThat(task.pointExists()).isTrue());

        clock.advance(Duration.ofMinutes(11));
        worker.cycle();
        Map<String, float[]> vectors = qdrant.retrieve(fall).orElseThrow().vectors();
        assertThat(vectors).containsKeys("text", "frame");
        assertThat(vectors.get("frame")).isEqualTo(frame);
        assertThat(ledgerRow(fall).get("text_indexed_at")).isNotNull();
    }

    /**
     * 재검토 S-1(포기 경로): 옛 text 벡터 삭제는 됐는데 응답이 유실되면(워커 쉼, 포기 기록 없음) 장부에 옛 hash 가 남으면 안 된다 —
     * 이름을 되돌려 문장이 그 hash 로 돌아오면 다음 사이클이 건너뛰어 "인덱싱됨" 인데 벡터가 없게 된다. 지우기 전에 비우므로 다시 쓴다.
     */
    @Test
    void aDropWhoseResultWasLostDoesNotLeaveAStaleHash() {
        String mom = profile("엄마");
        String fall = save(fall(mom));
        worker.cycle();
        Object originalHash = ledgerRow(fall).get("text_hash");
        embedder.failWhen.put("어머니", http("embedding", 422));
        rename(mom, "어머니");
        for (int i = 0; i < 4; i++) {
            worker.cycle();
            clock.advance(Duration.ofMinutes(11));
        }
        qdrant.afterWrite = id -> {
            qdrant.afterWrite = null;
            throw io();                                                          // 삭제는 됐는데 응답 유실
        };
        assertThat(worker.cycle()).isEqualTo(Cycle.DEPENDENCY_DOWN);              // 5번째 실패 → 포기하며 지우기
        assertThat(qdrant.retrieve(fall)).isEmpty();
        assertThat(ledgerRow(fall)).containsEntry("attempts", 4).containsEntry("text_hash", null);

        rename(mom, "엄마");                                                    // 문장이 옛 hash 로 돌아온다
        clock.advance(Duration.ofMinutes(11));
        assertThat(worker.cycle()).isEqualTo(Cycle.WORKED);
        assertThat(qdrant.retrieve(fall).orElseThrow().vectors()).containsKey("text");   // 다시 썼다(건너뛰지 않음)
        assertThat(ledgerRow(fall)).containsEntry("text_hash", originalHash).containsEntry("attempts", 0);
    }

    /** 재검토 권장: 쓰기 전 무효화가 DB 오류로 실패하면 Qdrant 쓰기는 한 번도 없다(장부와 Qdrant 가 어긋나지 않음), 워커는 쉰다. */
    @Test
    void aFailedInvalidationWritesNothingToQdrant() {
        String mom = profile("엄마");
        String fall = save(fall(mom));
        worker.cycle();
        float[] original = qdrant.retrieve(fall).orElseThrow().vectors().get("text");
        Object originalHash = ledgerRow(fall).get("text_hash");
        rename(mom, "할머니");
        AtomicInteger writes = new AtomicInteger();
        qdrant.beforeWrite = id -> writes.incrementAndGet();
        ((TrackedLedger) ledger).failInvalidate = new DataAccessResourceFailureException("connection reset");

        assertThat(worker.cycle()).isEqualTo(Cycle.DEPENDENCY_DOWN);

        assertThat(writes).hasValue(0);
        assertThat(qdrant.retrieve(fall).orElseThrow().vectors().get("text")).isEqualTo(original);
        assertThat(ledgerRow(fall)).containsEntry("text_hash", originalHash);
        ((TrackedLedger) ledger).failInvalidate = null;
        qdrant.beforeWrite = null;
        clock.advance(Duration.ofMinutes(11));
        assertThat(worker.cycle()).isEqualTo(Cycle.WORKED);                       // 회복 뒤 정상 진행
        assertThat(qdrant.retrieve(fall).orElseThrow().vectors().get("text")).isNotEqualTo(original);
    }

    /** 포기 직전까지(4번 실패) — 이름을 바꿔 다시 렌더링한 문장의 임베딩이 계속 거부된다. 원래 text 벡터는 Qdrant 에 남아 있다. */
    private String almostGivenUp() {
        String mom = profile("엄마");
        String fall = save(fall(mom));
        worker.cycle();
        embedder.failWhen.put("어머니", http("embedding", 422));
        rename(mom, "어머니");
        for (int i = 0; i < 4; i++) {
            worker.cycle();
            clock.advance(Duration.ofMinutes(11));
        }
        assertThat(ledgerRow(fall)).containsEntry("attempts", 4);
        assertThat(ledgerRow(fall).get("text_hash")).isNotNull();
        return fall;
    }

    /**
     * 재검토 should-fix a: 포기하며 지우기 전의 무효화가 DB 오류로 실패하면 삭제는 한 번도 없다 — 장부(hash 있음)와 Qdrant(벡터 있음)가
     * 어긋나지 않고, 포기도 기록되지 않는다. 회복 뒤 다음 사이클이 정상으로 포기한다(벡터 삭제·hash 비움·attempts 5).
     */
    @Test
    void aFailedInvalidationWhenGivingUpDeletesNothing() {
        String fall = almostGivenUp();
        float[] original = qdrant.retrieve(fall).orElseThrow().vectors().get("text");
        Object originalHash = ledgerRow(fall).get("text_hash");
        AtomicInteger deletes = new AtomicInteger();
        qdrant.beforeWrite = id -> deletes.incrementAndGet();
        ((TrackedLedger) ledger).failInvalidate = new DataAccessResourceFailureException("connection reset");

        assertThat(worker.cycle()).isEqualTo(Cycle.DEPENDENCY_DOWN);

        assertThat(deletes).hasValue(0);
        assertThat(qdrant.retrieve(fall).orElseThrow().vectors().get("text")).isEqualTo(original);
        assertThat(ledgerRow(fall)).containsEntry("text_hash", originalHash).containsEntry("attempts", 4);
        ((TrackedLedger) ledger).failInvalidate = null;
        qdrant.beforeWrite = null;
        clock.advance(Duration.ofMinutes(11));
        worker.cycle();
        assertThat(qdrant.retrieve(fall)).isEmpty();
        assertThat(ledgerRow(fall)).containsEntry("text_hash", null).containsEntry("attempts", 5);
    }

    /**
     * 재검토 should-fix b: 옛 벡터 삭제는 됐는데 포기 기록(giveUpText)이 DB 오류로 실패해도 장부에 옛 hash 가 남지 않는다 — 지우기 전에
     * 비웠으므로. 장부는 "인덱싱 안 됨"(hash 없음), Qdrant 는 벡터 없음으로 맞고, 회복 뒤 다음 사이클이 다시 시도해 포기를 기록한다
     * (없는 포인트 삭제는 성공).
     */
    @Test
    void aFailedGiveUpRecordAfterTheDropLeavesNoStaleHash() {
        String fall = almostGivenUp();
        ((TrackedLedger) ledger).failGiveUp = new DataAccessResourceFailureException("connection reset");

        assertThat(worker.cycle()).isEqualTo(Cycle.DEPENDENCY_DOWN);

        assertThat(qdrant.retrieve(fall)).isEmpty();
        assertThat(ledgerRow(fall)).containsEntry("text_hash", null).containsEntry("text_indexed_at", null)
                .containsEntry("attempts", 4);
        ((TrackedLedger) ledger).failGiveUp = null;
        clock.advance(Duration.ofMinutes(11));
        worker.cycle();
        assertThat(qdrant.retrieve(fall)).isEmpty();
        assertThat(ledgerRow(fall)).containsEntry("text_hash", null).containsEntry("attempts", 5);
    }

    private void setOverride(String eventId, String text) {
        db.sql("""
                        insert into event_tag_overrides (event_id, text) values (:id, :text)
                        on conflict (event_id) do update set text = excluded.text
                        """).param("id", eventId).param("text", text).update();
    }

    @Test
    void aTagEditRevivesAGivenUpEvent() {
        String fall = save(fall("unknown-1"));
        embedder.failWhen.put("등록되지 않은 사람이 넘어졌다", http("embedding", 422));
        for (int i = 0; i < 5; i++) {
            worker.cycle();
            clock.advance(Duration.ofMinutes(11));
        }
        assertThat(ledgerRow(fall)).containsEntry("attempts", 5);
        assertThat(worker.cycle()).isEqualTo(Cycle.IDLE);

        db.sql("insert into event_tag_overrides (event_id, text) values (:id, '고친 문장')").param("id", fall).update();
        ledger.tagEdited(fall);

        assertThat(worker.cycle()).isEqualTo(Cycle.WORKED);
        assertThat(ledgerRow(fall)).containsEntry("attempts", 0)
                .containsEntry("text_hash", KoreanSentenceRenderer.hash("고친 문장"));
        assertThat(qdrant.retrieve(fall).orElseThrow().vectors()).containsKey("text");
    }

    /** 6-3 C 검토 S-2: 다시 렌더링을 포기하면 옛 문장(지운·바뀐 이름)의 text 벡터를 지운다 — 이미지 벡터가 없으면 포인트째. */
    @Test
    void givingUpAReRenderDropsTheOldTextPoint() {
        String mom = profile("엄마");
        String fall = save(fall(mom));
        worker.cycle();
        assertThat(qdrant.retrieve(fall)).isPresent();
        embedder.failWhen.put("어머니", http("embedding", 422));                   // 새 문장만 거부
        rename(mom, "어머니");

        for (int i = 1; i <= 5; i++) {
            worker.cycle();
            clock.advance(Duration.ofMinutes(11));
            assertThat(ledgerRow(fall)).containsEntry("attempts", i);
            if (i < 5) {
                assertThat(qdrant.retrieve(fall)).isPresent();                      // 포기 전에는 옛 벡터 유지(검색 공백 없음)
            }
        }

        assertThat(qdrant.retrieve(fall)).isEmpty();
        assertThat(ledgerRow(fall)).containsEntry("text_hash", null).containsEntry("text_indexed_at", null);
        assertThat(worker.cycle()).isEqualTo(Cycle.IDLE);                         // 포기 상태는 유지
    }

    @Test
    void givingUpAReRenderKeepsTheImageVectors() throws IOException {
        worker = imageWorker(true, 8);
        String mom = profile("엄마");
        String fall = save(fall(mom));
        keyframe(fall, jpeg(640, 360));
        worker.cycle();
        embedder.failWhen.put("어머니", http("embedding", 422));
        rename(mom, "어머니");

        for (int i = 0; i < 5; i++) {
            worker.cycle();
            clock.advance(Duration.ofMinutes(11));
        }

        assertThat(qdrant.retrieve(fall).orElseThrow().vectors()).containsOnlyKeys("frame");
        assertThat(ledgerRow(fall).get("image_indexed_at")).isNotNull();
        assertThat(ledgerRow(fall)).containsEntry("text_hash", null).containsEntry("attempts", 5);
    }

    /** 포기하며 지우다 Qdrant 가 장애면 워커 전체가 쉬고(이벤트를 세지 않음), 회복 뒤 지우고 포기를 기록한다. */
    @Test
    void aDropDuringAnOutagePausesTheWorkerAndIsRedoneAfterwards() {
        String mom = profile("엄마");
        String fall = save(fall(mom));
        worker.cycle();
        embedder.failWhen.put("어머니", http("embedding", 422));
        rename(mom, "어머니");
        for (int i = 0; i < 4; i++) {
            worker.cycle();
            clock.advance(Duration.ofMinutes(11));
        }
        qdrant.beforeWrite = id -> {
            throw new RagDependencyException("qdrant", "delete", 503);
        };
        assertThat(worker.cycle()).isEqualTo(Cycle.DEPENDENCY_DOWN);              // 5번째 실패 — 지우기가 장애
        assertThat(ledgerRow(fall)).containsEntry("attempts", 4);
        assertThat(worker.pausedUntil()).isAfter(clock.instant());
        qdrant.beforeWrite = null;
        clock.advance(Duration.ofMinutes(11));
        worker.cycle();
        assertThat(ledgerRow(fall)).containsEntry("attempts", 5).containsEntry("text_hash", null);
        assertThat(qdrant.retrieve(fall)).isEmpty();
    }

    /** 지우기를 Qdrant 가 거부(4xx)하면 attempts 를 올리지 않고 backoff 뒤 다시 지운다 — 포기를 기록하면 옛 벡터가 영영 남는다. */
    @Test
    void aRejectedDropIsPostponedWithBackoff() {
        String mom = profile("엄마");
        String fall = save(fall(mom));
        worker.cycle();
        embedder.failWhen.put("어머니", http("embedding", 422));
        rename(mom, "어머니");
        for (int i = 0; i < 4; i++) {
            worker.cycle();
            clock.advance(Duration.ofMinutes(11));
        }
        qdrant.failFor.put(fall, http("qdrant", 400));

        worker.cycle();
        assertThat(ledgerRow(fall)).containsEntry("attempts", 4);
        assertThat(((java.sql.Timestamp) ledgerRow(fall).get("next_attempt_at")).toInstant()).isAfter(clock.instant());
        assertThat(qdrant.retrieve(fall)).isPresent();
        assertThat(worker.cycle()).isEqualTo(Cycle.IDLE);                         // backoff 동안은 다시 안 함

        qdrant.failFor.clear();
        clock.advance(Duration.ofMinutes(11));
        worker.cycle();
        assertThat(ledgerRow(fall)).containsEntry("attempts", 5).containsEntry("text_hash", null);
        assertThat(qdrant.retrieve(fall)).isEmpty();
    }

    /** 장부에는 hash 가 없는데(Qdrant 쓰기 뒤 장부 기록 실패) 벡터는 있는 경우도 포기할 때 지운다. */
    @Test
    void givingUpDropsAVectorTheLedgerDidNotKnowAbout() {
        String fall = save(fall("unknown-1"));
        worker.cycle();
        db.sql("update event_index set text_hash = null, text_indexed_at = null, text_profile_version = null,"
                + " text_model = null, text_render_version = null where event_id = :id").param("id", fall).update();
        embedder.failWhen.put("등록되지 않은 사람이 넘어졌다", http("embedding", 422));

        for (int i = 0; i < 5; i++) {
            worker.cycle();
            clock.advance(Duration.ofMinutes(11));
        }

        assertThat(qdrant.retrieve(fall)).isEmpty();
        assertThat(ledgerRow(fall)).containsEntry("attempts", 5);
    }

    /** 같은 사이클에 텍스트를 포기(포인트째 삭제)하고 첫 이미지를 쓰면 upsert — PointNotFound·resetPoint 로 포기가 풀리지 않는다. */
    @Test
    void anImageWrittenInTheCycleThatGivesUpTheTextDoesNotReviveIt() throws IOException {
        worker = imageWorker(true, 8);
        String mom = profile("엄마");
        String fall = save(fall(mom));
        worker.cycle();                                                          // 텍스트만(클립 전)
        embedder.failWhen.put("어머니", http("embedding", 422));
        rename(mom, "어머니");
        for (int i = 0; i < 4; i++) {
            worker.cycle();
            clock.advance(Duration.ofMinutes(11));
        }
        keyframe(fall, jpeg(640, 360));                                          // 5번째 사이클에 첫 이미지

        worker.cycle();

        assertThat(qdrant.retrieve(fall).orElseThrow().vectors()).containsOnlyKeys("frame");
        assertThat(ledgerRow(fall)).containsEntry("attempts", 5).containsEntry("text_hash", null);
        assertThat(ledgerRow(fall).get("image_indexed_at")).isNotNull();
        clock.advance(Duration.ofMinutes(11));
        assertThat(worker.cycle()).isEqualTo(Cycle.IDLE);                         // 포기 유지
    }

    /**
     * 6-3 E 검토 E-1: 실제 배포 경로 — 이전 템플릿(ko-1)의 hash·버전으로 기록된 이벤트는 모두 다시 렌더링되어 재임베딩되고(hash 가
     * 버전을 포함), 현재 버전이 기록된 뒤에는 더 할 일이 없다.
     */
    @Test
    void aTemplateUpgradeReEmbedsEverySentenceOnce() {
        String a = save(fall("unknown-1"));
        String b = save(fall("unknown-2").addPlaces(com.spatialcam.edge.event.v1.PlaceObject.newBuilder()
                .setClassId(57).setRelation(com.spatialcam.edge.event.v1.PlaceRelation.PLACE_RELATION_ON)));
        worker.cycle();
        db.sql("update event_index set text_render_version = 'ko-1', text_hash = 'hash-from-ko-1'").update();   // 배포 전 상태
        int calls = embedder.passageCalls.get();

        assertThat(worker.cycle()).isEqualTo(Cycle.WORKED);

        assertThat(embedder.passageCalls.get()).isEqualTo(calls + 1);            // 두 문장을 한 배치로 재임베딩
        assertThat(ledgerRow(a)).containsEntry("text_render_version", KoreanSentenceRenderer.RENDER_VERSION)
                .containsEntry("text_hash", KoreanSentenceRenderer.hash("등록되지 않은 사람이 넘어졌다."));
        assertThat(ledgerRow(b)).containsEntry("text_hash", KoreanSentenceRenderer.hash("등록되지 않은 사람이 소파 위에서 넘어졌다."));
        assertThat(worker.cycle()).isEqualTo(Cycle.IDLE);
    }

    /** 6-3 E: 기록된 템플릿 버전만 다르고 문장 hash 가 이미 현재 것이면(같은 서버의 재기록) 임베딩 없이 기록만. */
    @Test
    void aTemplateChangeReRendersAndReEmbedsOnlyChangedSentences() {
        String plain = save(fall("unknown-1"));
        String onCouch = save(fall("unknown-2").addPlaces(com.spatialcam.edge.event.v1.PlaceObject.newBuilder()
                .setClassId(57).setRelation(com.spatialcam.edge.event.v1.PlaceRelation.PLACE_RELATION_ON)));
        worker.cycle();
        int calls = embedder.passageCalls.get();
        db.sql("update event_index set text_render_version = 'ko-1'").update();   // 이전 템플릿으로 기록된 상태

        assertThat(worker.cycle()).isEqualTo(Cycle.WORKED);

        assertThat(embedder.passageCalls.get()).isEqualTo(calls);                // 같은 문장 — 다시 쓰지 않는다
        assertThat(ledgerRow(plain)).containsEntry("text_render_version", KoreanSentenceRenderer.RENDER_VERSION);
        assertThat(ledgerRow(onCouch)).containsEntry("text_render_version", KoreanSentenceRenderer.RENDER_VERSION);
        assertThat(ledgerRow(onCouch).get("text_hash")).isEqualTo(KoreanSentenceRenderer.hash("등록되지 않은 사람이 소파 위에서 넘어졌다."));
        assertThat(worker.cycle()).isEqualTo(Cycle.IDLE);
    }

    /** version 은 렌더링 전에 읽는다 — 렌더링 중에 또 바뀌면 옛 version 이 기록돼 다음 사이클이 다시 한다(이번엔 version 만). */
    @Test
    void aChangeDuringRenderingIsPickedUpByTheNextCycle() {
        // 워커는 처음부터 이것으로(초기화가 이 워커에서 돌게) — 렌더링 입력을 읽은 직후 한 번만 version 을 또 올린다
        java.util.concurrent.atomic.AtomicBoolean armed = new java.util.concurrent.atomic.AtomicBoolean();
        RenderInputStore racing = id -> {
            Optional<RenderInput> in = inputs.load(id);
            if (armed.compareAndSet(true, false)) {
                bumpVersion();                                                    // 읽은 뒤 또 바뀜
            }
            return in;
        };
        worker = newWorker(Duration.ofMinutes(5), 32, racing, renderer);
        String mom = profile("엄마");
        String named = save(fall(mom));
        worker.cycle();
        long renamed = rename(mom, "어머니");
        armed.set(true);
        int calls = embedder.passageCalls.get();

        worker.cycle();
        assertThat(profileVersion(named)).isEqualTo(renamed);                     // 읽었던 version
        assertThat(embedder.passageCalls.get()).isEqualTo(calls + 1);

        worker.cycle();
        assertThat(profileVersion(named)).isEqualTo(renamed + 1);
        assertThat(embedder.passageCalls.get()).isEqualTo(calls + 1);            // 같은 문장 — version 만
    }

    // ---------------------------------------------------------------- 6-2 이미지 벡터

    @Test
    void textAndImagesOfANewEventAreWrittenInOnePoint() throws IOException {
        worker = imageWorker(true, 8);
        String fall = save(fall("unknown-1").setBox(Rect.newBuilder().setX(200).setY(100).setWidth(300).setHeight(500))
                .setFrameWidth(1280).setFrameHeight(720));
        keyframe(fall, jpeg(640, 360));

        assertThat(worker.cycle()).isEqualTo(Cycle.WORKED);

        StoredPoint p = qdrant.retrieve(fall).orElseThrow();
        assertThat(p.vectors()).containsOnlyKeys("text", "frame", "person");     // upsert 1회에 셋 다
        assertThat(embedder.lastBoxes).singleElement().satisfies(b -> assertThat(b).containsExactly(100, 50, 150, 250));
        assertThat(ledgerRow(fall)).containsEntry("image_model", "fake-clip").containsEntry("image_attempts", 0);
        assertThat(ledgerRow(fall).get("image_indexed_at")).isNotNull();
        assertThat(ledgerRow(fall).get("text_indexed_at")).isNotNull();
        assertThat(worker.cycle()).isEqualTo(Cycle.IDLE);
    }

    @Test
    void clipArrivingAfterTheTextIsAddedToTheSamePointKeepingTheText() throws IOException {
        worker = imageWorker(true, 8);
        String transit = save(transit().setBox(Rect.newBuilder().setX(0).setY(0).setWidth(400).setHeight(600))
                .setFrameWidth(1280).setFrameHeight(720));
        worker.cycle();                                                          // 클립 전: 텍스트만
        float[] text = qdrant.retrieve(transit).orElseThrow().vectors().get("text");

        keyframe(transit, jpeg(640, 360));                                       // 클립 도착
        assertThat(worker.cycle()).isEqualTo(Cycle.WORKED);

        StoredPoint p = qdrant.retrieve(transit).orElseThrow();
        assertThat(p.vectors()).containsOnlyKeys("text", "frame", "person");     // update_vectors 로 더함
        assertThat(p.vectors().get("text")).containsExactly(text);
        assertThat(embedder.passageCalls.get()).isEqualTo(1);                    // 텍스트는 다시 안 함
    }

    @Test
    void eventsWhoseKeyframeIsALaterFrameGetTheFrameVectorOnly() throws IOException {
        worker = imageWorker(true, 8);
        String ended = save(base(EventType.EVENT_TYPE_LOITERING).setLoitering(LoiteringData.newBuilder()
                        .setPhase(LoiteringPhase.LOITERING_PHASE_ENDED).setDwellSec(40f).setEpisodeId("ep-late"))
                .setBox(Rect.newBuilder().setX(200).setY(100).setWidth(300).setHeight(500))
                .setFrameWidth(1280).setFrameHeight(720));
        keyframe(ended, jpeg(640, 360));

        worker.cycle();

        assertThat(embedder.lastBoxes).isEmpty();                                // box 는 마지막 관측, 대표 프레임은 수 초 뒤
        assertThat(qdrant.retrieve(ended).orElseThrow().vectors()).containsOnlyKeys("text", "frame");
    }

    @Test
    void personCropCanBeSwitchedOff() throws IOException {
        worker = imageWorker(false, 8);
        String fall = save(fall("unknown-1").setBox(Rect.newBuilder().setX(200).setY(100).setWidth(300).setHeight(500))
                .setFrameWidth(1280).setFrameHeight(720));
        keyframe(fall, jpeg(640, 360));

        worker.cycle();

        assertThat(qdrant.retrieve(fall).orElseThrow().vectors()).containsOnlyKeys("text", "frame");
    }

    @Test
    void missingOrUnreadableKeyframesAreSkippedWhileTextIsIndexed() {
        worker = imageWorker(true, 8);
        String missing = save(fall("unknown-1"));
        clipRow(missing, "keyframes/" + missing + ".jpg");                      // 행은 있는데 오브젝트 없음
        String broken = save(fall("unknown-2"));
        clipRow(broken, "keyframes/" + broken + ".jpg");
        storage.put("keyframes/" + broken + ".jpg", new byte[] {1, 2, 3}, "image/jpeg");   // JPEG 아님

        assertThat(worker.cycle()).isEqualTo(Cycle.WORKED);

        assertThat(ledgerRow(missing)).containsEntry("image_skipped", "keyframe-missing").containsEntry("image_attempts", 0);
        assertThat(ledgerRow(broken)).containsEntry("image_skipped", "keyframe-unreadable");
        assertThat(indexedCount()).isEqualTo(2);                                 // 텍스트는 그대로 인덱싱
        assertThat(embedder.imageCalls.get()).isZero();
        assertThat(worker.cycle()).isEqualTo(Cycle.IDLE);                        // skip 은 다시 할 일이 아니다
    }

    @Test
    void clipsWithoutAKeyframeAreSkippedAsAbsentWithoutReadingStorage() {
        worker = imageWorker(true, 1);                                           // 배치 1 — skip 은 배치 수에 세지 않는다
        String late1 = save(fall("unknown-1"));
        clipRow(late1, null);
        String late2 = save(fall("unknown-2"));
        clipRow(late2, null);

        assertThat(worker.cycle()).isEqualTo(Cycle.WORKED);

        assertThat(ledgerRow(late1)).containsEntry("image_skipped", "keyframe-absent").containsEntry("image_attempts", 0);
        assertThat(ledgerRow(late2)).containsEntry("image_skipped", "keyframe-absent");
        assertThat(indexedCount()).isEqualTo(2);                                 // 텍스트는 그대로 인덱싱
        assertThat(embedder.imageCalls.get()).isZero();
        assertThat(worker.cycle()).isEqualTo(Cycle.IDLE);                        // 다시 할 일이 아니다
    }

    @Test
    void anImageRejectedByTheServiceCountsOnlyImageAttempts() throws IOException {
        worker = imageWorker(true, 8);
        String bad = save(fall("unknown-1"));
        byte[] badJpeg = jpeg(320, 180);
        keyframe(bad, badJpeg);
        String good = save(fall("unknown-2"));
        keyframe(good, jpeg(640, 360));
        embedder.imageFailForLength.put(badJpeg.length, http("embedding", 422));

        assertThat(worker.cycle()).isEqualTo(Cycle.WORKED);

        assertThat(ledgerRow(bad)).containsEntry("image_attempts", 1).containsEntry("attempts", 0);
        assertThat(ledgerRow(bad).get("text_indexed_at")).isNotNull();          // 텍스트는 같은 포인트에 쓰임
        assertThat(qdrant.retrieve(bad).orElseThrow().vectors()).containsOnlyKeys("text");
        assertThat(qdrant.retrieve(good).orElseThrow().vectors()).containsKeys("text", "frame");
    }

    @Test
    void storageOutagePausesOnlyTheImagesAndTextKeepsFlowing() throws IOException {
        worker = imageWorker(true, 8);
        String fall = save(fall("unknown-1"));
        keyframe(fall, jpeg(640, 360));
        storage.down = true;

        assertThat(worker.cycle()).isEqualTo(Cycle.WORKED);

        assertThat(ledgerRow(fall).get("text_indexed_at")).isNotNull();         // 텍스트는 써진다
        assertThat(ledgerRow(fall)).containsEntry("image_attempts", 0);           // 스토리지 장애는 이벤트 실패가 아니다
        assertThat(worker.pausedUntil()).isEqualTo(Instant.MIN);                  // 워커 전체는 쉬지 않는다
        assertThat(worker.imagePausedUntil()).isAfter(clock.instant());

        // 이미지가 쉬는 동안 새 이벤트의 텍스트는 바로 인덱싱
        String next = save(transit());
        assertThat(worker.cycle()).isEqualTo(Cycle.WORKED);
        assertThat(ledgerRow(next).get("text_indexed_at")).isNotNull();

        storage.down = false;
        clock.advance(Duration.ofMinutes(11));
        assertThat(worker.cycle()).isEqualTo(Cycle.WORKED);
        assertThat(qdrant.retrieve(fall).orElseThrow().vectors()).containsKeys("text", "frame");
        assertThat(worker.imagePausedUntil()).isEqualTo(Instant.MIN);
    }

    @Test
    void anImageServiceOutageKeepsTheImagesPreparedBeforeIt() throws IOException {
        worker = imageWorker(true, 8);
        String first = save(fall("unknown-1"));                                     // 더 최근 → 먼저
        keyframe(first, jpeg(640, 360));
        String second = save(fall("unknown-2"));
        byte[] stalls = jpeg(320, 180);
        keyframe(second, stalls);
        embedder.imageFailForLength.put(stalls.length, http("embedding", 503));

        assertThat(worker.cycle()).isEqualTo(Cycle.WORKED);

        assertThat(qdrant.retrieve(first).orElseThrow().vectors()).containsKeys("text", "frame");   // 멈추기 전 것도 씀
        assertThat(qdrant.retrieve(second).orElseThrow().vectors()).containsOnlyKeys("text");
        assertThat(ledgerRow(second)).containsEntry("image_attempts", 0);
        assertThat(worker.imagePausedUntil()).isAfter(clock.instant());
        int calls = embedder.imageCalls.get();
        worker.cycle();
        assertThat(embedder.imageCalls.get()).isEqualTo(calls);                      // 쉬는 동안 이미지는 안 함
    }

    /** 같은 이벤트에서 연속으로 멈추는데 서비스 health 는 정상 → 그 이미지 탓으로 센다(무한 정지 방지). */
    @Test
    void anImageThatKeepsStallingTheServiceIsEventuallyBlamed() throws IOException {
        worker = imageWorker(true, 8);
        String fall = save(fall("unknown-1"));
        byte[] poison = jpeg(320, 180);
        keyframe(fall, poison);
        embedder.imageFailForLength.put(poison.length, http("embedding", 503));

        for (int i = 1; i < IndexingWorker.STALLS_BEFORE_BLAME; i++) {
            worker.cycle();
            assertThat(ledgerRow(fall)).containsEntry("image_attempts", 0);
            assertThat(worker.imagePausedUntil()).isAfter(clock.instant());
            clock.advance(Duration.ofMinutes(11));
        }
        worker.cycle();

        assertThat(ledgerRow(fall)).containsEntry("image_attempts", 1);
        assertThat(worker.imagePausedUntil()).isEqualTo(Instant.MIN);
    }

    /** 재검토 S1: 정지 횟수는 이벤트별 — 새 이벤트가 계속 들어와 성공해도 문제 프레임의 횟수는 지워지지 않는다. */
    @Test
    void aStallingImageIsBlamedEvenWhileNewEventsKeepSucceeding() throws IOException {
        worker = imageWorker(true, 8);
        String poison = save(fall("unknown-1"));
        byte[] bad = jpeg(320, 180);
        keyframe(poison, bad);
        embedder.imageFailForLength.put(bad.length, http("embedding", 503));

        for (int i = 0; i < IndexingWorker.STALLS_BEFORE_BLAME; i++) {
            String fresh = save(fall("unknown-2").setWallTimeUnixMs(T0.minusSeconds(10 - i).toEpochMilli()));
            keyframe(fresh, jpeg(640, 360));                                         // 더 최근 → 먼저 처리, 성공
            worker.cycle();
            assertThat(qdrant.retrieve(fresh).orElseThrow().vectors()).containsKey("frame");
            clock.advance(Duration.ofMinutes(11));
        }

        assertThat(ledgerRow(poison)).containsEntry("image_attempts", 1);
        assertThat(worker.imagePausedUntil()).isEqualTo(Instant.MIN);
    }

    /** 재검토 S2: 한 사이클에 이미지 성공 0 + 거부 2건 이상 = 서비스·계약 어긋남 — 이벤트를 세지 않고 이미지 쪽만 쉰다. */
    @Test
    void imagesAllRejectedInOneCyclePauseTheImagesInsteadOfCountingThem() throws IOException {
        worker = imageWorker(true, 8);
        String a = save(fall("unknown-1"));
        byte[] ja = jpeg(320, 180);
        keyframe(a, ja);
        String b = save(fall("unknown-2"));
        byte[] jb = jpeg(640, 360);
        keyframe(b, jb);
        embedder.imageFailForLength.put(ja.length, http("embedding", 422));
        embedder.imageFailForLength.put(jb.length, http("embedding", 422));

        assertThat(worker.cycle()).isEqualTo(Cycle.WORKED);

        assertThat(ledgerRow(a)).containsEntry("image_attempts", 0);
        assertThat(ledgerRow(b)).containsEntry("image_attempts", 0);
        assertThat(ledgerRow(a).get("text_indexed_at")).isNotNull();                // 텍스트는 그대로
        assertThat(worker.imagePausedUntil()).isAfter(clock.instant());
    }

    /** 혼자 거부된 이미지는 여전히 그 이벤트 탓. */
    @Test
    void aLoneRejectedImageIsCountedAgainstItsEvent() throws IOException {
        worker = imageWorker(true, 8);
        String fall = save(fall("unknown-1"));
        byte[] bad = jpeg(320, 180);
        keyframe(fall, bad);
        embedder.imageFailForLength.put(bad.length, http("embedding", 422));

        worker.cycle();

        assertThat(ledgerRow(fall)).containsEntry("image_attempts", 1);
        assertThat(worker.imagePausedUntil()).isEqualTo(Instant.MIN);
    }

    /** 재검토 S3: 바뀐 대표 프레임을 쓸 수 없으면(skip) 옛 frame·person 벡터를 지운다 — text 는 그대로. */
    @Test
    void aReplacedKeyframeThatCannotBeUsedDropsTheOldImageVectors() throws IOException {
        worker = imageWorker(true, 8);
        String fall = save(fall("unknown-1").setBox(Rect.newBuilder().setX(200).setY(100).setWidth(300).setHeight(500))
                .setFrameWidth(1280).setFrameHeight(720));
        keyframe(fall, jpeg(640, 360));
        worker.cycle();
        assertThat(qdrant.retrieve(fall).orElseThrow().vectors()).containsOnlyKeys("text", "frame", "person");

        storage.objects.remove("keyframes/" + fall + ".jpg");                       // 재전송된 클립의 프레임이 없음
        bumpClip(fall);
        worker.cycle();

        assertThat(ledgerRow(fall)).containsEntry("image_skipped", "keyframe-missing");
        assertThat(qdrant.retrieve(fall).orElseThrow().vectors()).containsOnlyKeys("text");
        assertThat(worker.cycle()).isEqualTo(Cycle.IDLE);
    }

    /** 재검토 S3: 새 프레임에서 crop 이 생략되면 옛 person 벡터를 지운다(frame 은 새것). */
    @Test
    void aReplacedKeyframeWithoutACropDropsTheOldPersonVector() throws IOException {
        worker = imageWorker(true, 8);
        String fall = save(fall("unknown-1").setBox(Rect.newBuilder().setX(200).setY(100).setWidth(300).setHeight(500))
                .setFrameWidth(1280).setFrameHeight(720));
        keyframe(fall, jpeg(640, 360));
        worker.cycle();
        float[] oldFrame = qdrant.retrieve(fall).orElseThrow().vectors().get("frame");

        storage.put("keyframes/" + fall + ".jpg", jpeg(640, 480), "image/jpeg");    // 비율이 달라 crop 생략
        bumpClip(fall);
        worker.cycle();

        StoredPoint p = qdrant.retrieve(fall).orElseThrow();
        assertThat(p.vectors()).containsOnlyKeys("text", "frame");
        assertThat(p.vectors().get("frame")).isNotEqualTo(oldFrame);
        assertThat(ledgerRow(fall).get("image_indexed_at")).isNotNull();
        assertThat(worker.cycle()).isEqualTo(Cycle.IDLE);
    }

    /** 리뷰 N2: 박스가 거부되면 박스 없이 한 번 더 — frame 은 얻는다. */
    @Test
    void aRejectedCropFallsBackToTheFrameOnly() throws IOException {
        worker = imageWorker(true, 8);
        String fall = save(fall("unknown-1").setBox(Rect.newBuilder().setX(200).setY(100).setWidth(300).setHeight(500))
                .setFrameWidth(1280).setFrameHeight(720));
        keyframe(fall, jpeg(640, 360));
        embedder.boxFail = http("embedding", 422);

        worker.cycle();

        assertThat(qdrant.retrieve(fall).orElseThrow().vectors()).containsOnlyKeys("text", "frame");
        assertThat(ledgerRow(fall)).containsEntry("image_attempts", 0);
        assertThat(embedder.imageCalls.get()).isEqualTo(2);
    }

    @Test
    void anOversizedKeyframeIsSkippedWithoutSendingIt() {
        worker = imageWorker(true, 8);
        String fall = save(fall("unknown-1"));
        clipRow(fall, "keyframes/" + fall + ".jpg");
        storage.put("keyframes/" + fall + ".jpg", new byte[IndexingWorker.MAX_KEYFRAME_BYTES + 1], "image/jpeg");

        worker.cycle();

        assertThat(ledgerRow(fall)).containsEntry("image_skipped", "keyframe-too-large");
        assertThat(embedder.imageCalls.get()).isZero();
    }

    /** 리뷰 S8: text·image 를 함께 쓰다 거부되면 텍스트만 다시 써서 원인 쪽만 센다. */
    @Test
    void aRejectedCombinedWriteBlamesOnlyTheSideThatCausedIt() throws IOException {
        worker = imageWorker(true, 8);
        String imageBad = save(fall("unknown-1"));
        keyframe(imageBad, jpeg(640, 360));
        qdrant.failWithImage = http("qdrant", 400);

        assertThat(worker.cycle()).isEqualTo(Cycle.WORKED);

        assertThat(ledgerRow(imageBad).get("text_indexed_at")).isNotNull();         // 텍스트만으로는 됨
        assertThat(ledgerRow(imageBad)).containsEntry("attempts", 0).containsEntry("image_attempts", 1);
        assertThat(qdrant.retrieve(imageBad).orElseThrow().vectors()).containsOnlyKeys("text");

        qdrant.failWithImage = null;
        String textBad = save(fall("unknown-2"));
        keyframe(textBad, jpeg(320, 180));
        qdrant.failFor.put(textBad, http("qdrant", 400));                          // 이 이벤트는 무엇을 써도 거부

        worker.cycle();

        assertThat(ledgerRow(textBad)).containsEntry("attempts", 1).containsEntry("image_attempts", 0);
    }

    /** 장부는 포인트가 있다는데 Qdrant 에 없을 때 이미지만 쓰는 경우 → 이미지로 새로 만들고, 텍스트는 다음 사이클에 합류. */
    @Test
    void aLostPointIsRecreatedByTheImageAndTheTextJoinsIt() throws IOException {
        worker = imageWorker(true, 8);
        String fall = save(fall("unknown-1"));
        worker.cycle();                                                          // 텍스트만(클립 전)
        qdrant.delete(fall);                                                     // Qdrant 데이터 유실
        keyframe(fall, jpeg(640, 360));

        worker.cycle();                                                          // update_vectors 404 → 리셋 → upsert(이미지)
        assertThat(qdrant.retrieve(fall).orElseThrow().vectors()).containsOnlyKeys("frame");
        assertThat(ledgerRow(fall).get("text_indexed_at")).isNull();             // 리셋으로 텍스트가 다시 할 일

        worker.cycle();                                                          // 텍스트가 같은 포인트에 합류
        assertThat(qdrant.retrieve(fall).orElseThrow().vectors()).containsOnlyKeys("text", "frame");
        assertThat(ledgerRow(fall).get("image_indexed_at")).isNotNull();
    }

    @Test
    void aClipDimensionChangeStopsTheCycleButKeepsTheText() throws IOException {
        worker = imageWorker(true, 8);
        String fall = save(fall("unknown-1"));
        keyframe(fall, jpeg(640, 360));
        embedder.imageDim = 5;                                                   // 컬렉션은 3

        assertThat(worker.cycle()).isEqualTo(Cycle.DEPENDENCY_DOWN);

        assertThat(ledgerRow(fall).get("text_indexed_at")).isNotNull();
        assertThat(ledgerRow(fall)).containsEntry("image_attempts", 0);           // 모델 문제 — 이벤트 탓 아님
        assertThat(status.state()).isNotEqualTo(RagStatus.State.READY);
    }

    /** 리뷰 N5·S4: 클립이 다시 오면 skip 도 풀리고, 인덱싱된 이미지도 새 프레임으로 다시 한다. */
    @Test
    void aReplacedKeyframeIsIndexedAgain() throws IOException {
        worker = imageWorker(true, 8);
        String fall = save(fall("unknown-1"));
        clipRow(fall, "keyframes/" + fall + ".jpg");                             // 오브젝트가 아직 없음
        worker.cycle();
        assertThat(ledgerRow(fall)).containsEntry("image_skipped", "keyframe-missing");

        storage.put("keyframes/" + fall + ".jpg", jpeg(640, 360), "image/jpeg");  // 엣지가 클립을 다시 보냄
        db.sql("update clips set updated_at = updated_at + interval '1 second' where event_id = :id")
                .param("id", fall).update();
        worker.cycle();
        assertThat(ledgerRow(fall)).containsEntry("image_skipped", null);
        float[] before = qdrant.retrieve(fall).orElseThrow().vectors().get("frame");

        storage.put("keyframes/" + fall + ".jpg", jpeg(320, 180), "image/jpeg");  // 대표 프레임 교체
        db.sql("update clips set updated_at = updated_at + interval '1 second' where event_id = :id")
                .param("id", fall).update();
        worker.cycle();
        assertThat(qdrant.retrieve(fall).orElseThrow().vectors().get("frame")).isNotEqualTo(before);
        assertThat(worker.cycle()).isEqualTo(Cycle.IDLE);
    }

    /** 리뷰 N4: 그 사이 사라진 이벤트는 이미지로 포인트를 만들지 않는다. */
    @Test
    void vanishedEventsGetNoImagePoint() throws IOException {
        String fall = save(fall("unknown-1"));
        keyframe(fall, jpeg(640, 360));
        RenderInputStore vanished = id -> id.equals(fall) ? Optional.empty() : inputs.load(id);
        worker = newWorker(Duration.ofMinutes(5), 32, vanished, renderer, Duration.ZERO, true, true, 8);

        worker.cycle();

        assertThat(qdrant.retrieve(fall)).isEmpty();
        assertThat(embedder.imageCalls.get()).isZero();
    }

    @Test
    void imagesBeyondTheCycleLimitWaitForTheNextCycle() throws IOException {
        worker = imageWorker(true, 1);
        String a = save(fall("unknown-1"));
        keyframe(a, jpeg(640, 360));
        String b = save(fall("unknown-2"));
        keyframe(b, jpeg(640, 360));

        worker.cycle();
        assertThat(embedder.imageCalls.get()).isEqualTo(1);
        assertThat(indexedCount()).isEqualTo(2);                                 // 텍스트는 상한과 무관

        worker.cycle();
        assertThat(embedder.imageCalls.get()).isEqualTo(2);
        assertThat(qdrant.retrieve(a).orElseThrow().vectors()).containsKey("frame");
        assertThat(qdrant.retrieve(b).orElseThrow().vectors()).containsKey("frame");
    }

    /**
     * 지운 이벤트(V23)의 포인트를 지운다. Qdrant 가 실패하면 기록을 "아직" 으로 두고 다음 사이클에 다시 한다. 다른 이벤트의 포인트는
     * 그대로다.
     */
    @Test
    void vectorsOfDeletedEventsAreRemovedAndRetriedAfterAQdrantFailure() {
        worker.deletedVectors(new DeletedVectorStore(db));
        String gone = save(fall("unknown-1"));
        String kept = save(fall("unknown-2"));
        worker.cycle();
        assertThat(pointCount()).isEqualTo(2);
        db.sql("insert into deleted_events (event_id, camera_id) values (?, ?)").params(gone, CAMERA).update();
        db.sql("delete from events where event_id = ?").param(gone).update();

        qdrant.failFor.put(gone, http("qdrant", 503));
        worker.cycle();
        assertThat(pointCount()).isEqualTo(2);
        assertThat(db.sql("select vectors_purged_at is null from deleted_events where event_id = ?").param(gone)
                .query(Boolean.class).single()).isTrue();

        qdrant.failFor.clear();
        worker.cycle();
        assertThat(qdrant.retrieve(gone)).isEmpty();
        assertThat(qdrant.retrieve(kept)).isPresent();
        assertThat(db.sql("select vectors_purged_at is not null from deleted_events where event_id = ?").param(gone)
                .query(Boolean.class).single()).isTrue();
    }

    /**
     * 워커가 이벤트를 읽은 <b>뒤에</b> 삭제가 커밋되면 그 사이클은 포인트를 쓴다(이미 읽었으므로). 지운 기록이 "아직" 이라 다음 사이클이
     * 지운다.
     */
    @Test
    void aPointWrittenForAnEventDeletedMidCycleIsRemovedByTheNextCycle() {
        worker.deletedVectors(new DeletedVectorStore(db));
        String gone = save(fall("unknown-1"));
        qdrant.beforeWrite = id -> {   // 읽기와 쓰기 사이에 삭제가 커밋된다
            db.sql("insert into deleted_events (event_id, camera_id) values (?, ?) on conflict do nothing")
                    .params(gone, CAMERA).update();
            db.sql("delete from events where event_id = ?").param(gone).update();
        };

        worker.cycle();
        qdrant.beforeWrite = null;
        assertThat(qdrant.retrieve(gone)).as("written by the cycle that had already read the event").isPresent();

        worker.cycle();
        assertThat(qdrant.retrieve(gone)).isEmpty();
        assertThat(db.sql("select vectors_purged_at is not null from deleted_events where event_id = ?").param(gone)
                .query(Boolean.class).single()).isTrue();
    }

    /**
     * 정리가 끝난 것으로 적힌 기록은 건드리지 않는다. 삭제 보정이 그 기록을 다시 "아직" 으로 돌리면(삭제와 겹쳐 다시 저장·인덱싱된
     * 이벤트) 다음 사이클이 다시 지운다. 인덱싱이 꺼진 상태에서도 정리는 한다.
     */
    @Test
    void aRecordResetByTheCorrectionSweepIsPurgedAgainEvenWhileIndexingIsStopped() {
        worker.deletedVectors(new DeletedVectorStore(db));
        String again = save(fall("unknown-1"));
        worker.cycle();
        assertThat(qdrant.retrieve(again)).isPresent();
        db.sql("insert into deleted_events (event_id, camera_id, vectors_purged_at) values (?, ?, now())")
                .params(again, CAMERA).update();
        db.sql("delete from events where event_id = ?").param(again).update();

        worker.cycle();
        assertThat(qdrant.retrieve(again)).as("not pending - left alone").isPresent();

        db.sql("update deleted_events set vectors_purged_at = null where event_id = ?").param(again).update();
        status.stopIndexing("test");
        assertThat(worker.cycle()).isEqualTo(Cycle.STOPPED);
        assertThat(qdrant.retrieve(again)).isEmpty();
    }

    /**
     * 정리는 인덱서가 기다리는 중(임베딩 서비스 준비 전·쉬는 중)에도 한다. 컬렉션이 없어서 난 404 는 지울 것이 없는 것 — 끝난 것으로
     * 적는다. 컬렉션이 있는데 404 가 오면(주소 오설정·프록시) 끝난 것으로 적지 않는다.
     */
    @Test
    void vectorCleanupRunsWhileTheIndexerWaitsAndOnlyAMissingCollectionCountsAsDone() {
        worker.deletedVectors(new DeletedVectorStore(db));
        embedder.ready = false;
        String first = tombstone(1);
        qdrant.failFor.put(first, http("qdrant", 404));
        assertThat(worker.cycle()).isEqualTo(Cycle.NOT_READY);
        assertThat(qdrant.aliasTarget()).isEmpty();
        assertThat(vectorsPurged(first)).isTrue();

        String second = tombstone(1);
        qdrant.failFor.put(second, http("qdrant", 404));
        assertThat(worker.cycle()).isEqualTo(Cycle.PAUSED);
        assertThat(vectorsPurged(second)).isTrue();

        embedder.ready = true;
        clock.advance(RETRY_BASE);
        save(fall("unknown-1"));
        worker.cycle();
        assertThat(qdrant.aliasTarget()).isPresent();
        String third = tombstone(1);
        qdrant.failFor.put(third, http("qdrant", 404));
        worker.cycle();
        assertThat(vectorsPurged(third)).as("a 404 although the collection exists is a failure").isFalse();
        qdrant.failFor.clear();
        worker.cycle();
        assertThat(vectorsPurged(third)).isTrue();
    }

    /** 한 건의 실패는 뒤 기록을 막지 않는다. 연속 3건이면 Qdrant 장애로 보고 그 사이클의 정리를 멈춘다(다음 사이클에 다시). */
    @Test
    void aFailingRecordDoesNotBlockTheOnesBehindItButThreeInARowEndTheCycle() {
        worker.deletedVectors(new DeletedVectorStore(db));
        save(fall("unknown-1"));
        worker.cycle();
        String bad = tombstone(500);
        String behindOne = tombstone(400);
        qdrant.failFor.put(bad, http("qdrant", 503));

        worker.cycle();
        assertThat(vectorsPurged(bad)).isFalse();
        assertThat(vectorsPurged(behindOne)).isTrue();

        String bad2 = tombstone(490);
        String bad3 = tombstone(480);
        String behindThree = tombstone(300);
        qdrant.failFor.put(bad2, http("qdrant", 503));
        qdrant.failFor.put(bad3, http("qdrant", 503));
        worker.cycle();
        assertThat(vectorsPurged(behindThree)).as("three failures in a row end this cycle's cleanup").isFalse();

        qdrant.failFor.clear();
        worker.cycle();
        for (String id : List.of(bad, bad2, bad3, behindThree)) {
            assertThat(vectorsPurged(id)).as(id).isTrue();
        }
    }

    /** 벡터 정리가 아직인 삭제 기록(이벤트 행은 없다). @param minutesAgo 지운 시각 — 정리는 오래된 것부터 */
    private String tombstone(int minutesAgo) {
        String id = CAMERA + "-gone-" + UUID.randomUUID();
        db.sql("insert into deleted_events (event_id, camera_id, deleted_at) values (?, ?, now() - (? * interval '1 minute'))")
                .params(id, CAMERA, minutesAgo).update();
        return id;
    }

    private boolean vectorsPurged(String eventId) {
        return db.sql("select vectors_purged_at is not null from deleted_events where event_id = ?").param(eventId)
                .query(Boolean.class).single();
    }

    @Test
    void firstReadyCreatesTheCollectionAndIndexesTextOnlyForIndexableTypes() {
        String fall = save(fall("unknown-1"));
        String loiter = save(loitering("cam-w-ep1"));
        save(base(EventType.EVENT_TYPE_UNKNOWN_DETECTED));          // 정체성 이벤트 — 인덱싱 대상 아님

        assertThat(worker.cycle()).isEqualTo(Cycle.WORKED);

        assertThat(status.state()).isEqualTo(RagStatus.State.READY);
        assertThat(qdrant.aliasTarget()).contains(collection());
        CollectionInfo info = qdrant.collection(collection()).orElseThrow();
        assertThat(info.vectorSizes()).isEqualTo(DIMS);
        assertThat(info.payloadIndexes()).contains("camera_id", "wall_time_ms", "hour_kst", "type", "class_id");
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

        bumpVersion();                                              // 다시 렌더링(이름 변경 경로) — 문장은 그대로
        assertThat(worker.cycle()).isEqualTo(Cycle.WORKED);
        assertThat(embedder.passageCalls.get()).isEqualTo(1);       // hash·모델이 같아 재임베딩 생략
        assertThat(indexedCount()).isEqualTo(2);

        db.sql("update event_index set text_hash = 'stale', text_indexed_at = null where event_id = :id")
                .param("id", a).update();                           // 문장이 바뀐 경우 → update_vectors
        assertThat(worker.cycle()).isEqualTo(Cycle.WORKED);
        assertThat(embedder.passageCalls.get()).isEqualTo(2);
        assertThat(pointCount()).isEqualTo(2);                      // 같은 포인트(UUIDv5)
        assertThat(ledgerRow(a).get("text_hash")).isNotEqualTo("stale");
    }

    /** reviewer S5: 같은 차원의 다른 모델로 바꾼 뒤에는 문장이 같아도 다시 임베딩한다(옛 벡터에 새 모델 이름을 붙이지 않게). */
    @Test
    void sameSentenceWithADifferentModelIsReembedded() {
        String a = save(fall("unknown-1"));
        worker.cycle();

        embedder.textModel = "fake-text-2";                         // 같은 4d, 다른 모델 — 재시작
        status = new RagStatus();
        worker = newWorker(Duration.ofMinutes(5), 32);
        bumpVersion();                                              // 다시 렌더링 — 문장·hash 는 그대로(태그 수정은 hash 를 비워 이 검사를 못 함)

        assertThat(worker.cycle()).isEqualTo(Cycle.WORKED);
        assertThat(embedder.passageCalls.get()).isEqualTo(2);
        assertThat(ledgerRow(a)).containsEntry("text_model", "fake-text-2");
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

    /** reviewer S1: 컬렉션을 새로 만들어야 했으면 장부 전체를 리셋 — "인덱싱됨" 인데 비어 있는 컬렉션이 남지 않게. */
    @Test
    void lostCollectionIsRecreatedAndEveryEventReindexed() throws Exception {
        String a = save(fall("unknown-1"));
        worker.cycle();
        rawQdrant("DELETE", "/collections/" + collection(), null);   // 볼륨 유실·컬렉션 삭제
        String b = save(transit());

        clock.advance(RETRY_MAX);
        assertThat(worker.cycle()).isEqualTo(Cycle.DEPENDENCY_DOWN); // upsert 404(컬렉션 없음) → 재초기화
        assertThat(status.state()).isEqualTo(RagStatus.State.STARTING);

        clock.advance(RETRY_MAX);
        assertThat(worker.cycle()).isEqualTo(Cycle.WORKED);
        assertThat(qdrant.retrieve(a)).isPresent();                  // 장부는 indexed 였지만 다시 썼다
        assertThat(qdrant.retrieve(b)).isPresent();
        assertThat(pointCount()).isEqualTo(2);
        assertThat(maxAttempts()).isZero();
    }

    /** reviewer S2: 컬렉션은 있는데 payload 인덱스가 빠졌으면(생성 중 실패) 초기화가 채운다. */
    @Test
    void missingPayloadIndexesAreRestoredOnInitialization() throws Exception {
        rawQdrant("PUT", "/collections/" + collection(), """
                {"vectors":{"text":{"size":4,"distance":"Cosine"},"frame":{"size":3,"distance":"Cosine"},
                            "person":{"size":3,"distance":"Cosine"}}}
                """);
        qdrant.pointAliasTo(collection());
        assertThat(qdrant.collection(collection()).orElseThrow().payloadIndexes()).isEmpty();
        save(fall("unknown-1"));

        assertThat(worker.cycle()).isEqualTo(Cycle.WORKED);

        assertThat(qdrant.collection(collection()).orElseThrow().payloadIndexes())
                .contains("camera_id", "wall_time_ms", "hour_kst", "type", "class_id");
        qdrant.ensurePayloadIndexes(collection());                   // 멱등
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

    /** reviewer S4: health 가 ready 여도 모델 이름이 없으면 준비 안 됨(장부에 기록할 수 없다). */
    @Test
    void healthWithoutAModelNameIsNotReady() {
        save(fall("unknown-1"));
        embedder.textModel = null;

        assertThat(worker.cycle()).isEqualTo(Cycle.NOT_READY);
        assertThat(qdrant.aliasTarget()).isEmpty();

        embedder.textModel = "fake-text";
        clock.advance(RETRY_BASE);
        assertThat(worker.cycle()).isEqualTo(Cycle.WORKED);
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

    /** reviewer S3: 모든 이벤트가 같이 거부되면(스키마 불일치 422, 프록시 HTML, 벡터 이름 400) 이벤트 탓이 아니다. */
    @Test
    void serviceWideRejectionIsAnOutageNotPerEventFailures() {
        save(fall("unknown-1"));
        save(transit());
        save(loitering("cam-w-ep9"));
        embedder.failWhen.put("다.", http("embedding", 422));         // 모든 문장이 거부됨

        assertThat(worker.cycle()).isEqualTo(Cycle.DEPENDENCY_DOWN);
        assertThat(maxAttempts()).isZero();

        embedder.failWhen.put("다.", new RagDependencyException("embedding", "embed-text", Reason.MALFORMED,
                "malformed response"));                              // 프록시가 HTML 을 줌
        clock.advance(RETRY_MAX);
        assertThat(worker.cycle()).isEqualTo(Cycle.DEPENDENCY_DOWN);
        assertThat(maxAttempts()).isZero();

        embedder.failWhen.clear();
        qdrant.failAll = http("qdrant", 400);                         // 벡터 이름 불일치 등 — 모든 쓰기가 거부됨
        clock.advance(RETRY_MAX);
        assertThat(worker.cycle()).isEqualTo(Cycle.DEPENDENCY_DOWN);
        assertThat(maxAttempts()).isZero();

        qdrant.failAll = null;
        clock.advance(RETRY_MAX);
        assertThat(worker.cycle()).isEqualTo(Cycle.WORKED);
        assertThat(indexedCount()).isEqualTo(3);
    }

    @Test
    void missingCollectionResponseReinitializes() {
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

    /** reviewer N2: Postgres 오류는 이벤트 탓이 아니다 — 쉬고 다시. */
    @Test
    void databaseErrorsPauseTheWorkerWithoutCountingFailures() {
        save(fall("unknown-1"));
        worker.cycle();
        String b = save(transit());
        RenderInputStore broken = id -> {
            throw new DataAccessResourceFailureException("connection reset");
        };
        worker = newWorker(Duration.ofMinutes(5), 32, broken, renderer);
        status.ready();

        assertThat(worker.cycle()).isEqualTo(Cycle.DEPENDENCY_DOWN);
        assertThat(ledgerRows(b)).isEmpty();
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

        for (int i = 2; i <= 5; i++) {                                // 이제 혼자 — 혼자 있는 422 는 그 이벤트 탓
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

        // 혼자 남은 500 은 비교 대상이 없어 장애로 본다 (사용자 결정 — 새 이벤트가 오면 그때 판정)
        clock.advance(RETRY_MAX);
        assertThat(worker.cycle()).isEqualTo(Cycle.DEPENDENCY_DOWN);
        assertThat(ledgerRow(poison)).containsEntry("attempts", 1);

        // 모두 500 이면 서비스 장애 — 세지 않는다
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
    void unreadableResponseForALoneEventIsThatEventsFault() {
        String a = save(fall("unknown-1"));
        embedder.failWhen.put("넘어졌다",
                new RagDependencyException("embedding", "embed-text", Reason.MALFORMED, "malformed response"));

        worker.cycle();

        assertThat(ledgerRow(a)).containsEntry("attempts", 1)
                .containsEntry("last_error", "embedding embed-text failed: malformed response");
    }

    /** reviewer N2: 렌더러에서 어떤 예외가 나도 그 이벤트만 실패하고 배치는 계속된다. */
    @Test
    void anyRenderErrorFailsOnlyThatEvent() {
        String broken = save(fall("boom"));
        String ok = save(transit());
        KoreanSentenceRenderer exploding = new KoreanSentenceRenderer() {
            @Override
            public KoreanSentenceRenderer.Rendered render(RenderInput in) {
                if ("boom".equals(in.subject().localId())) {
                    throw new NullPointerException();
                }
                return super.render(in);
            }
        };
        worker = newWorker(Duration.ofMinutes(5), 32, inputs, exploding);

        assertThat(worker.cycle()).isEqualTo(Cycle.WORKED);
        assertThat(ledgerRow(broken)).containsEntry("attempts", 1)
                .containsEntry("last_error", "render failed: NullPointerException");
        assertThat(ledgerRow(ok).get("text_indexed_at")).isNotNull();
    }

    // ---------------------------------------------------------------- 차원 불일치: 장애처럼 쉬다가 연속 5번이면 끈다

    @Test
    void dimensionMismatchBacksOffAndRecoversWhenTheModelIsFixed() {
        save(fall("unknown-1"));
        createCollectionWithTextDim(8);                              // 예전(8d) 모델로 만든 컬렉션

        assertThat(worker.cycle()).isEqualTo(Cycle.NOT_READY);
        assertThat(status.state()).isEqualTo(RagStatus.State.STARTING);
        assertThat(worker.pausedUntil()).isEqualTo(T0.plus(RETRY_BASE));
        clock.advance(RETRY_BASE);
        assertThat(worker.cycle()).isEqualTo(Cycle.NOT_READY);
        assertThat(worker.pausedUntil()).isEqualTo(clock.instant().plus(RETRY_BASE.multipliedBy(2)));
        assertThat(embedder.passageCalls.get()).isZero();
        assertThat(ledgerCount()).isZero();                          // 이벤트는 실패로 기록하지 않는다

        embedder.textDim = 8;                                        // 맞는 모델로 되돌림
        clock.advance(RETRY_BASE.multipliedBy(2));
        assertThat(worker.cycle()).isEqualTo(Cycle.WORKED);
        assertThat(status.state()).isEqualTo(RagStatus.State.READY);
        assertThat(indexedCount()).isEqualTo(1);
    }

    @Test
    void fiveConsecutiveDimensionMismatchesStopIndexing() {
        save(fall("unknown-1"));
        createCollectionWithTextDim(8);

        for (int i = 1; i <= 4; i++) {
            assertThat(worker.cycle()).as("mismatch %d", i).isEqualTo(Cycle.NOT_READY);
            clock.advance(RETRY_MAX);
        }
        assertThat(worker.cycle()).isEqualTo(Cycle.STOPPED);        // 5번째

        assertThat(status.state()).isEqualTo(RagStatus.State.INDEXING_STOPPED);
        assertThat(status.stoppedReason()).contains("5 consecutive dimension mismatches");
        assertThat(ledgerCount()).isZero();                          // 미처리로 남는다 → 설정 수정 후 인덱싱
        clock.advance(RETRY_MAX);
        assertThat(worker.cycle()).isEqualTo(Cycle.STOPPED);
        assertThat(embedder.passageCalls.get()).isZero();
    }

    @Test
    void embeddingDimensionChangingAtRuntimeIsRetriedThenGivenUp() {
        save(fall("unknown-1"));
        worker.cycle();
        save(transit());

        embedder.textDim = 8;                                        // 실행 중 모델 교체 → 응답 차원이 바뀜
        clock.advance(RETRY_MAX);
        assertThat(worker.cycle()).isEqualTo(Cycle.DEPENDENCY_DOWN);
        assertThat(status.state()).isEqualTo(RagStatus.State.STARTING);

        embedder.textDim = 4;                                        // 되돌리면 이어서 처리
        clock.advance(RETRY_MAX);
        assertThat(worker.cycle()).isEqualTo(Cycle.WORKED);
        assertThat(indexedCount()).isEqualTo(2);

        save(loitering("cam-w-ep4"));
        embedder.textDim = 8;                                        // 이번엔 계속 → 응답 1번 + 초기화 4번 = 연속 5번
        for (int i = 1; i <= 4; i++) {
            clock.advance(RETRY_MAX);
            assertThat(worker.cycle()).as("mismatch %d", i).isIn(Cycle.DEPENDENCY_DOWN, Cycle.NOT_READY);
        }
        clock.advance(RETRY_MAX);
        assertThat(worker.cycle()).isEqualTo(Cycle.STOPPED);
        assertThat(maxAttempts()).isZero();                          // 이벤트 탓으로 세지 않는다
    }

    // ---------------------------------------------------------------- 단일 스레드 계약

    /**
     * reviewer N5: 배치 2 로 여러 사이클이 실제로 임베딩·쓰기·장부 기록을 하게 하고, 그 모든 호출(임베더·Qdrant·장부)을 한
     * 추적기로 감싸 동시 진입이 없었는지와 실행 스레드를 본다.
     */
    @Test
    void allWorkRunsOnTheSingleWorkerThreadEvenUnderConcurrentWakes() throws Exception {
        for (int i = 0; i < 12; i++) {
            save(i % 2 == 0 ? fall("unknown-" + i) : transit());
        }
        embedder.delayMs = 3;                                        // 겹칠 기회를 만든다
        worker = newWorker(Duration.ofMillis(20), 2);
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
        assertThat(embedder.passageCalls.get()).isGreaterThanOrEqualTo(6);   // 배치 2 → 최소 6 사이클이 실제로 일했다
        assertThat(tracker.calls.get()).isGreaterThan(30);
        assertThat(tracker.maxInFlight.get()).isEqualTo(1);
        assertThat(tracker.threads).containsExactly(IndexingWorker.THREAD_NAME);
    }

    /**
     * 실서버에서 발견: 백로그가 sweep 주기에 묶여 배치 하나/30 s 로만 줄었다. 배치를 꽉 채워 처리하면 바로 다음 사이클을 맡겨
     * sweep(여기선 1시간)을 기다리지 않고 다 비운다.
     */
    @Test
    void fullBatchesChainUntilTheBacklogIsEmpty() throws Exception {
        for (int i = 0; i < 10; i++) {
            save(i % 2 == 0 ? fall("unknown-" + i) : transit());
        }
        worker = newWorker(Duration.ofHours(1), 2);
        worker.start();

        awaitSettled(() -> indexedCount() == 10);                     // 다 비웠고, 맡겨 둔 사이클도 없다
        worker.stop();

        assertThat(indexedCount()).isEqualTo(10);                    // 첫 sweep 1번 + 이어 붙인 사이클들
        assertThat(embedder.passageCalls.get()).isEqualTo(5);
        // 배치 5번 + 빈 due 1번(IDLE) — 그 뒤로는 sweep(1h)까지 아무것도 돌지 않는다
        assertThat(dueCalls()).hasSize(6);
        assertThat(worker.cyclesRun()).isEqualTo(6);
    }

    /** 이어 붙일 때는 chain-delay 만큼 쉰다 — 백필 동안 검색 질의가 임베딩 서비스에 끼어들 자리. */
    @Test
    void chainedCyclesAreSpacedByTheChainDelay() throws Exception {
        for (int i = 0; i < 6; i++) {
            save(transit());
        }
        worker = newWorker(Duration.ofHours(1), 2, Duration.ofMillis(120));
        worker.start();
        awaitCondition(() -> indexedCount() == 6 && dueCalls().size() == 4);
        worker.stop();

        List<Long> at = dueCalls();
        for (int i = 1; i < at.size(); i++) {
            assertThat(TimeUnit.NANOSECONDS.toMillis(at.get(i) - at.get(i - 1))).as("gap %d", i).isGreaterThanOrEqualTo(110);
        }
    }

    /**
     * 88f3a8e reviewer S1: 사이클 <b>도중</b> 들어온 알림 wake 가 간격을 없애지 못한다. 고치기 전에는 그 wake 가 "바로" 로
     * 먼저 예약되고 끝난 사이클의 이어 붙이기 요청이 합치기로 버려져, 다음 사이클이 간격 없이(사이클 길이 ≈ 수십 ms 뒤) 돌았다.
     */
    @Test
    void wakesDuringACycleDoNotShortenTheChainDelay() throws Exception {
        for (int i = 0; i < 8; i++) {
            save(transit());
        }
        embedder.delayMs = 30;                                        // 사이클이 간격보다 훨씬 짧다 — 간격이 사라지면 드러난다
        Duration chain = Duration.ofMillis(300);
        worker = newWorker(Duration.ofHours(1), 2, chain);
        worker.start();
        AtomicBoolean notifying = new AtomicBoolean(true);
        Thread notifier = new Thread(() -> {
            while (notifying.get()) {
                worker.on(new EventRecorded("x", CAMERA, KoreanSentenceRenderer.TYPE_TRANSIT));
                try {
                    Thread.sleep(5);
                } catch (InterruptedException e) {
                    return;
                }
            }
        });
        notifier.start();
        try {
            awaitCondition(() -> indexedCount() == 8 && dueCalls().size() >= 5);
        } finally {
            notifying.set(false);
            notifier.join();
        }
        worker.stop();

        // 일한 사이클 4번(첫 sweep + 이어 붙인 3번) + 이어 붙인 빈 사이클 1번. 그 뒤는 간격 밖의 알림 wake 라 대상이 아니다
        List<Long> at = dueCalls().subList(0, 5);
        for (int i = 1; i < at.size(); i++) {
            long gap = at.get(i) - at.get(i - 1);
            assertThat(gap).as("gap %d = %d ms", i, TimeUnit.NANOSECONDS.toMillis(gap)).isGreaterThanOrEqualTo(chain.toNanos());
        }
    }

    /**
     * 9cc4c2b reviewer S1: 주기 sweep 도 간격 안에서는 사이클을 돌리지 않는다(간격 뒤 wake 가 맡겨져 있으므로 건너뛴다).
     * chain-delay ≤ sweep-interval(기동 검증)이라 sweep 을 간격보다 조금 길게 둔다 — sweep 은 자기 실행이 끝난 때부터 세므로
     * 첫 sweep 사이클 뒤 250 ms 에 오고, 그때는 이어 붙인 둘째 사이클(200 ms 에 시작)의 간격 안이다. 건너뛰지 않으면 그
     * sweep 이 수십 ms 만에 사이클을 돌려 간격이 깨진다.
     */
    @Test
    void sweepsDuringTheGapDoNotShortenTheChainDelay() throws Exception {
        for (int i = 0; i < 10; i++) {
            save(transit());
        }
        Duration chain = Duration.ofMillis(200);
        worker = newWorker(Duration.ofMillis(250), 2, chain);
        worker.start();
        awaitCondition(() -> indexedCount() == 10 && dueCalls().size() >= 6);
        worker.stop();

        // 일한 사이클 5번(첫 sweep + 이어 붙인 4번) + 이어 붙인 빈 사이클 1번. 그 뒤는 평시 sweep 이라 대상이 아니다
        List<Long> at = dueCalls().subList(0, 6);
        for (int i = 1; i < at.size(); i++) {
            long gap = at.get(i) - at.get(i - 1);
            assertThat(gap).as("gap %d = %d ms", i, TimeUnit.NANOSECONDS.toMillis(gap)).isGreaterThanOrEqualTo(chain.toNanos());
        }
    }

    /**
     * 간격은 이어 붙인 직후에만 생긴다 — 백로그를 다 비운 뒤 들어온 알림은 chain-delay 를 기다리지 않고 바로 돈다
     * (평시 인덱싱 지연이 늘지 않는다).
     */
    @Test
    void notificationsAfterTheBacklogDoNotWaitForTheChainDelay() throws Exception {
        for (int i = 0; i < 4; i++) {
            save(transit());
        }
        Duration chain = Duration.ofSeconds(1);
        worker = newWorker(Duration.ofHours(1), 2, chain);
        worker.start();
        awaitSettled(() -> indexedCount() == 4);
        assertThat(dueCalls()).hasSize(3);                            // 일 2번 + 이어 붙인 빈 사이클 1번

        String later = save(transit());
        long notified = System.nanoTime();
        worker.on(new EventRecorded(later, CAMERA, KoreanSentenceRenderer.TYPE_TRANSIT));
        awaitCondition(() -> dueCalls().size() == 4);
        long latency = dueCalls().get(3) - notified;
        awaitCondition(() -> !ledgerRows(later).isEmpty());
        worker.stop();

        assertThat(TimeUnit.NANOSECONDS.toMillis(latency)).as("notification → cycle").isLessThan(chain.toMillis() / 2);
        assertThat(ledgerRow(later).get("text_indexed_at")).isNotNull();
    }

    /**
     * reviewer S3: 배치가 꽉 찼어도 장부를 하나도 바꾸지 못했으면 이어 붙이지 않는다(다음 due 가 같은 일을 또 가져오므로 —
     * 예: 기록이 모두 세대 불일치로 거부됨, 6-2 에서 아직 처리하지 않는 종류의 할 일만 남음).
     */
    @Test
    void fullBatchWithoutLedgerChangesDoesNotChain() throws Exception {
        save(fall("unknown-1"));
        save(transit());
        qdrant.beforeWrite = this::tagEdited;                         // 기록 직전마다 태그 수정 → 기록이 모두 거부됨
        worker = newWorker(Duration.ofHours(1), 2);
        worker.start();
        awaitSettled(() -> embedder.passageCalls.get() >= 1);
        worker.stop();

        assertThat(indexedCount()).isZero();
        assertThat(dueCalls()).hasSize(1);
        assertThat(worker.cyclesRun()).isEqualTo(1);
    }

    /** 장애로 쉬는 사이클은 이어 붙이지 않는다 — 다음 sweep(backoff)까지 기다린다. */
    @Test
    void outagesDoNotChainCycles() throws Exception {
        for (int i = 0; i < 10; i++) {
            save(transit());
        }
        embedder.failWhen.put("다.", http("embedding", 503));
        worker = newWorker(Duration.ofHours(1), 2);
        worker.start();
        awaitSettled(() -> embedder.passageCalls.get() >= 1);     // 첫 사이클(초기화 포함)이 임베딩까지 갔고, 맡겨 둔 사이클 없음
        worker.stop();

        assertThat(embedder.passageCalls.get()).isEqualTo(1);
        assertThat(maxAttempts()).isZero();
        assertThat(dueCalls()).hasSize(1);                            // reviewer S1: 사이클 수로 증명
        assertThat(worker.cyclesRun()).isEqualTo(1);
    }

    private static void awaitCondition(java.util.function.BooleanSupplier done) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (!done.getAsBoolean() && System.nanoTime() < deadline) {
            Thread.sleep(20);
        }
        assertThat(done.getAsBoolean()).as("condition within 20 s").isTrue();
    }

    /**
     * done 이 참이 되고 워커가 쉬는 상태(도는 사이클·맡겨 둔 wake 없음 — 워커 스레드에서 확인)가 될 때까지 기다린다.
     * "더 돌지 않음" 을 sleep 대신 이것으로 증명한다: 쉬는 상태면 다음 sweep(이 테스트들에선 1시간) 전까지 사이클이 없다.
     */
    private void awaitSettled(java.util.function.BooleanSupplier done) throws InterruptedException {
        awaitCondition(() -> {
            try {
                return done.getAsBoolean() && worker.settled();
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
    }

    /** 배치가 이벤트 고유 실패뿐이어도 바쁘게 돌지 않는다 — 실패한 이벤트는 backoff 로 due 에서 빠진다. */
    @Test
    void eventFailuresDoNotSpinTheChain() throws Exception {
        String poison = save(fall("unknown-1"));
        embedder.failWhen.put("넘어졌다", http("embedding", 422));
        worker = newWorker(Duration.ofHours(1), 1);                   // 배치 1 = 꽉 참 → 한 번 이어 붙임
        worker.start();
        awaitSettled(() -> !ledgerRows(poison).isEmpty());            // 첫 실패 기록 → 이어 붙은 사이클은 due 가 비어 멈춘다
        worker.stop();

        assertThat(embedder.passageCalls.get()).isEqualTo(1);
        assertThat(ledgerRow(poison)).containsEntry("attempts", 1);
        assertThat(dueCalls()).hasSize(2);                            // 실패 기록(장부 변경 1) → 한 번 이어 붙임 → 빈 due
        assertThat(worker.cyclesRun()).isEqualTo(2);
    }

    /** reviewer N1: stop 이 큐의 wake 를 버려도 재시작 후 wake 가 무시되지 않는다(합치기 표시가 남지 않게). */
    @Test
    void stoppedAndRestartedWorkerStillWakes() throws Exception {
        worker = newWorker(Duration.ofMinutes(5), 32);
        worker.start();
        for (int i = 0; i < 50; i++) {
            worker.wake();                                           // 첫 sweep(초기화) 중이면 큐에 남는다
        }
        worker.stop();                                               // 큐의 wake 가 버려져도
        // 종료 중 interrupt 로 끊긴 사이클이 남긴 전역 pause 는 시계가 흘러야 풀린다(테스트 시계는 멈춰 있다)
        clock.advance(RETRY_MAX);
        save(fall("unknown-1"));
        worker.start();
        Thread.sleep(200);                                           // startDelay 0 의 첫 sweep 이 지나간 뒤
        String later = save(transit());

        worker.wake();                                               // 무시되면 5분 sweep 까지 안 돈다
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (ledgerRows(later).isEmpty() && System.nanoTime() < deadline) {
            Thread.sleep(20);
        }
        worker.stop();
        assertThat(ledgerRows(later)).isNotEmpty();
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

    private IndexingWorker newWorker(Duration sweep, int batch) {
        return newWorker(sweep, batch, inputs, renderer, Duration.ZERO);
    }

    private IndexingWorker newWorker(Duration sweep, int batch, Duration chainDelay) {
        return newWorker(sweep, batch, inputs, renderer, chainDelay);
    }

    private IndexingWorker newWorker(Duration sweep, int batch, RenderInputStore in, KoreanSentenceRenderer r) {
        return newWorker(sweep, batch, in, r, Duration.ZERO);
    }

    private IndexingWorker newWorker(Duration sweep, int batch, RenderInputStore in, KoreanSentenceRenderer r,
                                     Duration chainDelay) {
        return newWorker(sweep, batch, in, r, chainDelay, false, true, 8);   // 6-1 테스트: 이미지 끔
    }

    /** 이미지 벡터를 켠 워커(6-2). */
    private IndexingWorker imageWorker(boolean personCrop, int imageBatch) {
        return newWorker(Duration.ofMinutes(5), 32, inputs, renderer, Duration.ZERO, true, personCrop, imageBatch);
    }

    private IndexingWorker newWorker(Duration sweep, int batch, RenderInputStore in, KoreanSentenceRenderer r,
                                     Duration chainDelay, boolean images, boolean personCrop, int imageBatch) {
        RagProperties props = new RagProperties(true, false, 5,
                new RagProperties.Embedding(URI.create("http://unused"), Duration.ofSeconds(1), Duration.ofSeconds(1),
                        Duration.ofSeconds(1)),
                new RagProperties.Qdrant(URI.create("http://unused"), null, qdrant.alias(), Duration.ofSeconds(1),
                        Duration.ofSeconds(1)),
                new RagProperties.Indexing(Duration.ZERO, sweep, batch, RETRY_BASE, RETRY_MAX, 5, chainDelay,
                        images, personCrop, imageBatch), RagProperties.Query.DEFAULTS);
        return new IndexingWorker(ledger, in, r, embedder, qdrant, storage, props, status, clock);
    }

    /** 장부 due() 를 부른 시각들(nanoTime) — 사이클이 실제로 일을 가져간 횟수. */
    private List<Long> dueCalls() {
        return ((TrackedLedger) ledger).dueAt;
    }

    private String collection() {
        return qdrant.alias() + "_v1";
    }

    private void createCollectionWithTextDim(int dim) {
        qdrant.createCollection(collection(), Map.of("text", dim, "frame", 3, "person", 3));
        qdrant.pointAliasTo(collection());
    }

    private static URI qdrantUrl() {
        return URI.create("http://" + QDRANT.getHost() + ":" + QDRANT.getMappedPort(6333));
    }

    /** 클라이언트에 없는 조작(컬렉션 삭제, 인덱스 없는 컬렉션 생성)을 Qdrant REST 로 직접. */
    private static void rawQdrant(String method, String path, String json) throws Exception {
        HttpRequest.Builder req = HttpRequest.newBuilder(qdrantUrl().resolve(path)).header("api-key", QdrantClientTests.KEY);
        req = json == null ? req.method(method, HttpRequest.BodyPublishers.noBody())
                : req.header("Content-Type", "application/json").method(method, HttpRequest.BodyPublishers.ofString(json));
        HttpResponse<String> res = HttpClient.newHttpClient().send(req.build(), HttpResponse.BodyHandlers.ofString());
        assertThat(res.statusCode()).as(method + " " + path).isEqualTo(200);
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

    /** 이 카메라의 등록 프로필 + version +1(ProfileService 와 같은 순서). */
    private String profile(String name) {
        String id = "p-" + UUID.randomUUID();
        db.sql("insert into profiles (profile_id, camera_id, name) values (:id, :camera, :name)")
                .param("id", id).param("camera", CAMERA).param("name", name).update();
        bumpVersion();
        return id;
    }

    private long rename(String profileId, String name) {
        db.sql("update profiles set name = :name where profile_id = :id").param("id", profileId).param("name", name)
                .update();
        return bumpVersion();
    }

    private long bumpVersion() {
        return db.sql("""
                        insert into camera_profile_versions (camera_id, version) values (:camera, 1)
                        on conflict (camera_id) do update set version = camera_profile_versions.version + 1
                        returning version
                        """).param("camera", CAMERA).query(Long.class).single();
    }

    private long profileVersion(String eventId) {
        return ((Number) ledgerRow(eventId).get("text_profile_version")).longValue();
    }

    /** 클립 재전송 흉내 — 대표 프레임의 판(updated_at)을 올린다. */
    private void bumpClip(String eventId) {
        db.sql("update clips set updated_at = updated_at + interval '1 second' where event_id = :id")
                .param("id", eventId).update();
    }

    /** 클립 행 + 스토리지의 대표 프레임. */
    private void keyframe(String eventId, byte[] jpeg) {
        String key = "keyframes/" + eventId + ".jpg";
        storage.put(key, jpeg, "image/jpeg");
        clipRow(eventId, key);
    }

    private void clipRow(String eventId, String keyframeKey) {
        db.sql("""
                        insert into clips (event_id, camera_id, object_key, content_type, size_bytes, keyframe_key)
                        values (:id, :camera, :key, 'video/mp4', 1, :keyframe)
                        """)
                .param("id", eventId).param("camera", CAMERA).param("key", "clips/" + eventId + ".mp4")
                .param("keyframe", keyframeKey, java.sql.Types.VARCHAR).update();
    }

    private static byte[] jpeg(int w, int h) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB), "jpeg", out);
        return out.toByteArray();
    }

    /** 6-3 태그 수정의 장부 쓰기(요청 트랜잭션에서 하는 것) — 실제 구현을 추적 없이 부른다(워커 호출 수·스레드 계측에 안 섞이게). */
    private void tagEdited(String eventId) {
        new JdbcEventIndexStore(db).tagEdited(eventId);
    }

    private long pointCount() {
        return qdrant.count(SearchFilter.cameras(Set.of(CAMERA)));
    }

    private int indexedCount() {
        return db.sql("select count(*) from event_index where text_indexed_at is not null").query(Integer.class).single();
    }

    private int ledgerCount() {
        return db.sql("select count(*) from event_index").query(Integer.class).single();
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
                .query(OffsetDateTime.class).single().toInstant();
    }

    private static RagDependencyException io() {
        return new RagDependencyException("embedding", "embed-text", Reason.IO, "ResourceAccessException");
    }

    private static RagDependencyException http(String service, int status) {
        return new RagDependencyException(service, QdrantClient.SERVICE.equals(service) ? "upsert" : "embed-text", status);
    }

    /** 워커가 부르는 외부 호출(임베더·Qdrant·장부)의 동시 진입과 실행 스레드를 센다. */
    static final class Tracker {

        final AtomicInteger inFlight = new AtomicInteger();
        final AtomicInteger maxInFlight = new AtomicInteger();
        final AtomicInteger calls = new AtomicInteger();
        final Set<String> threads = ConcurrentHashMap.newKeySet();

        <T> T around(Supplier<T> call) {
            threads.add(Thread.currentThread().getName());
            calls.incrementAndGet();
            maxInFlight.accumulateAndGet(inFlight.incrementAndGet(), Math::max);
            try {
                return call.get();
            } finally {
                inFlight.decrementAndGet();
            }
        }

        void around(Runnable call) {
            around(() -> {
                call.run();
                return null;
            });
        }
    }

    /** 실제 장부에 위임하며 호출을 추적한다. */
    static final class TrackedLedger implements EventIndexStore {

        private final EventIndexStore d;
        private final Tracker t;
        final List<Long> dueAt = new java.util.concurrent.CopyOnWriteArrayList<>();

        TrackedLedger(EventIndexStore delegate, Tracker tracker) {
            this.d = delegate;
            this.t = tracker;
        }

        @Override
        public List<Task> due(Instant now, int textLimit, int imageLimit, int maxAttempts, boolean withImage) {
            dueAt.add(System.nanoTime());
            return t.around(() -> d.due(now, textLimit, imageLimit, maxAttempts, withImage));
        }

        /** markTextIndexed 직전(= Qdrant 쓰기 뒤, 장부 기록 전)에 한 번 부른다 — ABA 재현용(검토 M-1). */
        volatile Consumer<String> beforeMarkText;

        @Override
        public boolean markTextIndexed(String eventId, String textHash, long profileVersion, String textModel,
                                       long expectedGeneration, Instant at) {
            Consumer<String> hook = beforeMarkText;
            if (hook != null) {
                hook.accept(eventId);
            }
            return t.around(() -> d.markTextIndexed(eventId, textHash, profileVersion, textModel, expectedGeneration, at));
        }

        @Override
        public boolean markImageIndexed(String eventId, String imageModel, Instant keyframeAt, Instant at) {
            return t.around(() -> d.markImageIndexed(eventId, imageModel, keyframeAt, at));
        }

        /** 무효화가 이 예외로 실패하게(DB 장애 흉내 — 재검토 권장 테스트). */
        volatile RuntimeException failInvalidate;

        @Override
        public boolean invalidateTextBeforeWrite(String eventId, long expectedGeneration) {
            RuntimeException e = failInvalidate;
            if (e != null) {
                throw e;
            }
            return t.around(() -> d.invalidateTextBeforeWrite(eventId, expectedGeneration));
        }

        @Override
        public boolean recordFailure(String eventId, String error, Instant nextAttemptAt, long expectedGeneration) {
            return t.around(() -> d.recordFailure(eventId, error, nextAttemptAt, expectedGeneration));
        }

        @Override
        public boolean recordImageFailure(String eventId, String error, Instant keyframeAt, Instant nextAttemptAt) {
            return t.around(() -> d.recordImageFailure(eventId, error, keyframeAt, nextAttemptAt));
        }

        @Override
        public boolean markImageSkipped(String eventId, String reason, Instant keyframeAt) {
            return t.around(() -> d.markImageSkipped(eventId, reason, keyframeAt));
        }

        @Override
        public boolean resetPoint(String eventId) {
            return t.around(() -> d.resetPoint(eventId));
        }

        @Override
        public boolean tagEdited(String eventId) {
            return t.around(() -> d.tagEdited(eventId));
        }

        /** 포기 기록이 이 예외로 실패하게(DB 장애 흉내 — 재검토 should-fix b). */
        volatile RuntimeException failGiveUp;

        @Override
        public boolean giveUpText(String eventId, String error, Instant nextAttemptAt, long expectedGeneration) {
            RuntimeException e = failGiveUp;
            if (e != null) {
                throw e;
            }
            return t.around(() -> d.giveUpText(eventId, error, nextAttemptAt, expectedGeneration));
        }

        @Override
        public boolean postponeText(String eventId, String error, Instant nextAttemptAt, long expectedGeneration) {
            return t.around(() -> d.postponeText(eventId, error, nextAttemptAt, expectedGeneration));
        }

        @Override
        public int resetAll() {
            return t.around(d::resetAll);
        }
    }

    /** 문장 → 결정적 단위 벡터(sha256). 특정 문구가 들어간 문장은 지정한 예외로 실패시킨다(배치면 배치 전체가 실패). */
    static final class FakeEmbedder extends EmbeddingClient {

        private final Tracker tracker;
        volatile boolean ready = true;
        volatile RagDependencyException down;
        volatile int textDim = 4;
        volatile String textModel = "fake-text";
        volatile long delayMs;
        final Map<String, RagDependencyException> failWhen = new ConcurrentHashMap<>();
        final AtomicInteger passageCalls = new AtomicInteger();

        FakeEmbedder(Tracker tracker) {
            super(null, null);
            this.tracker = tracker;
        }

        @Override
        public Health health() {
            return tracker.around(() -> {
                if (down != null) {
                    throw down;
                }
                return ready ? new Health(true, textModel, textDim, "fake-clip", 3)
                        : new Health(false, textModel, null, "fake-clip", null);
            });
        }

        @Override
        public Vectors embedPassages(List<String> sentences) {
            return tracker.around(() -> {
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
                return new Vectors(textModel, dim, sentences.stream().map(s -> vector(s, dim)).toList());
            });
        }

        final AtomicInteger imageCalls = new AtomicInteger();
        /** 마지막 이미지 호출의 crop 박스(이미지 px). */
        volatile List<int[]> lastBoxes = List.of();
        /** 이 바이트 길이의 JPEG 를 받으면 이 예외로 실패(이벤트별 이미지 실패 흉내). */
        final Map<Integer, RagDependencyException> imageFailForLength = new ConcurrentHashMap<>();
        /** 박스가 있는 호출만 이 예외로 실패(박스 거부 422 흉내). */
        volatile RagDependencyException boxFail;
        /** 이미지 응답 벡터 차원(health 의 clipDim 은 3 고정) — CLIP 차원 변경 흉내. */
        volatile int imageDim = 3;
        /** CLIP 질의 벡터 차원 — 컬렉션과 다르면 Qdrant 가 400 으로 거부한다(검색 S5). */
        volatile int clipQueryDim = 3;
        /** CLIP 질의 지연(ms) — 검색 degrade 시험. */
        volatile long clipDelayMs;

        @Override
        public ImageVectors embedImage(byte[] jpeg, List<int[]> boxes) {
            return tracker.around(() -> {
                imageCalls.incrementAndGet();
                if (down != null) {
                    throw down;
                }
                RagDependencyException fail = imageFailForLength.get(jpeg.length);
                if (fail != null) {
                    throw fail;
                }
                if (boxFail != null && !boxes.isEmpty()) {
                    throw boxFail;
                }
                lastBoxes = List.copyOf(boxes);
                int dim = imageDim;
                return new ImageVectors("fake-clip", dim, vector("frame:" + jpeg.length, dim),
                        boxes.stream().map(b -> vector("crop:" + java.util.Arrays.toString(b), dim)).toList());
            });
        }

        /** 질의 → 그 질의가 "의미상 같은" 문장 — 검색 테스트가 순위를 결정적으로 만들려고(없으면 질의 자체의 해시 벡터). */
        final Map<String, String> queryMeans = new ConcurrentHashMap<>();
        final AtomicInteger queryCalls = new AtomicInteger();
        /** 마지막으로 임베딩한 질의 문장 — 절제 "필터 끔" 이 검색어 전체를 쓰는지 확인용. */
        volatile String lastQuery;

        @Override
        public float[] embedQuery(String query) {
            return tracker.around(() -> {
                queryCalls.incrementAndGet();
                lastQuery = query;
                if (down != null) {
                    throw down;
                }
                return vector(queryMeans.getOrDefault(query, query), textDim);
            });
        }

        /** CLIP 질의만 실패시킨다(텍스트 질의는 그대로) — 검색 degrade 시험. */
        volatile RagDependencyException clipDown;
        final AtomicInteger clipQueryCalls = new AtomicInteger();

        /** CLIP 질의 → "clip:" + (의미상 같은 문장 또는 질의) 의 해시 벡터(3d) — 이미지 벡터를 같은 규칙으로 넣으면 1위가 된다. */
        @Override
        public float[] embedClipQuery(String query) {
            return tracker.around(() -> {
                clipQueryCalls.incrementAndGet();
                if (down != null) {
                    throw down;
                }
                if (clipDown != null) {
                    throw clipDown;
                }
                if (clipDelayMs > 0) {
                    try {
                        Thread.sleep(clipDelayMs);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
                return vector("clip:" + queryMeans.getOrDefault(query, query), clipQueryDim);
            });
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

    /** 실제 Qdrant 에 위임하되 쓰기에 장애·거부·끼어들기를 주입한다. 워커가 부르는 호출은 추적한다. */
    static final class FlakyQdrant extends QdrantClient {

        private final QdrantClient delegate;
        private final Tracker tracker;
        volatile RagDependencyException failAll;
        final Map<String, RagDependencyException> failFor = new ConcurrentHashMap<>();
        volatile Consumer<String> beforeWrite;
        /** 쓰기가 Qdrant 에 적용된 <b>뒤</b>에 부른다 — 예외를 던지면 "적용됐는데 응답 유실(timeout)" 흉내(재검토 SF-1). */
        volatile Consumer<String> afterWrite;
        /** frame 벡터가 든 쓰기만 이 예외로 거부(이미지 벡터 거부 흉내 — S8). */
        volatile RagDependencyException failWithImage;

        FlakyQdrant(QdrantClient delegate, Tracker tracker) {
            super(null, delegate.alias());
            this.delegate = delegate;
            this.tracker = tracker;
        }

        private void rejectImage(Map<String, float[]> vectors) {
            RagDependencyException e = failWithImage;
            if (e != null && vectors.containsKey(FRAME)) {
                throw e;
            }
        }

        private void after(String eventId) {
            Consumer<String> hook = afterWrite;
            if (hook != null) {
                hook.accept(eventId);
            }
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
            tracker.around(() -> {
                inject(point.eventId());
                rejectImage(vectors);
                delegate.upsert(point, vectors);
                after(point.eventId());
            });
        }

        @Override
        public void updateVectors(String eventId, Map<String, float[]> vectors) {
            tracker.around(() -> {
                inject(eventId);
                rejectImage(vectors);
                delegate.updateVectors(eventId, vectors);
                after(eventId);
            });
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
        public void ensurePayloadIndexes(String name) {
            delegate.ensurePayloadIndexes(name);
        }

        @Override
        public void pointAliasTo(String collection) {
            delegate.pointAliasTo(collection);
        }

        @Override
        public void delete(String eventId) {
            tracker.around(() -> {
                inject(eventId);
                delegate.delete(eventId);
                after(eventId);
            });
        }

        @Override
        public void deleteVectors(String eventId, List<String> names) {
            tracker.around(() -> {
                inject(eventId);
                delegate.deleteVectors(eventId, names);
                after(eventId);
            });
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

    /** 메모리 오브젝트 스토리지 — 대표 프레임 읽기만 쓴다. down 이면 일시 장애. */
    static final class FakeStorage implements ObjectStorage {

        final Map<String, byte[]> objects = new ConcurrentHashMap<>();
        volatile boolean down;

        @Override
        public void put(String key, java.nio.file.Path file, String contentType) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void put(String key, byte[] bytes, String contentType) {
            objects.put(key, bytes);
        }

        @Override
        public String downloadUrl(String key) {
            return "http://unused/" + key;
        }

        @Override
        public Optional<byte[]> read(String key) {
            if (down) {
                throw new ObjectStorageException("read failed: " + key, new IOException("storage down"));
            }
            return Optional.ofNullable(objects.get(key));
        }

        @Override
        public void delete(String key) {
            objects.remove(key);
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
