package com.spatialcam.server.search;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;

import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.qdrant.QdrantContainer;

import com.spatialcam.server.search.QdrantClient.IndexPoint;
import com.spatialcam.server.search.QdrantClient.ScoredPoint;
import com.spatialcam.server.search.QdrantClient.SearchFilter;
import com.spatialcam.server.search.QdrantClient.StoredPoint;
import com.spatialcam.server.search.QdrantClient.VectorQuery;

/**
 * 실제 Qdrant(compose 와 같은 이미지)로 클라이언트 동작을 고정한다 — rag_design 7절 "6-1 테스트로 고정":
 * update_vectors 가 다른 벡터를 보존하는지, upsert 멱등, 필터, 포인트 없음(404) 구분. 테스트마다 새 컬렉션·alias.
 * Spring 컨텍스트 없이 클라이언트를 직접 만든다(RAG bean 은 rag.enabled=true 일 때만 생긴다).
 */
@Testcontainers
class QdrantClientTests {

    static final String IMAGE = "qdrant/qdrant:v1.20.2";   // = compose.yaml
    static final String KEY = "test-qdrant-key";

    @Container
    static final QdrantContainer QDRANT = new QdrantContainer(IMAGE).withApiKey(KEY);

    static final Map<String, Integer> DIMS = Map.of(QdrantClient.TEXT, 4, QdrantClient.FRAME, 3, QdrantClient.PERSON, 3);
    static final Instant T0 = Instant.parse("2026-11-20T12:00:00Z");   // 21:00 KST

    String collection;
    QdrantClient client;

    @BeforeEach
    void freshCollection() {
        String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 10);
        collection = "events_t" + suffix;
        client = client("events_a" + suffix, KEY);
        client.createCollection(collection, DIMS);
        client.pointAliasTo(collection);
    }

    @Test
    void collectionAndAliasLifecycle() {
        assertThat(client.aliasTarget()).contains(collection);
        assertThat(client.collection(collection).orElseThrow().vectorSizes()).isEqualTo(DIMS);
        assertThat(client.collection(collection).orElseThrow().payloadIndexes())
                .containsExactlyInAnyOrder("camera_id", "wall_time_ms", "hour_kst", "type", "class_id");
        client.ensurePayloadIndexes(collection);   // 멱등 — 이미 있는 인덱스를 다시 걸어도 성공
        assertThat(client.collection(collection).orElseThrow().payloadIndexes()).hasSize(5);
        assertThat(client.collection("no_such_collection")).isEmpty();

        // 재구축: 새 컬렉션을 만들고 alias 를 옮긴다
        String next = collection + "_v2";
        client.createCollection(next, Map.of(QdrantClient.TEXT, 8, QdrantClient.FRAME, 3, QdrantClient.PERSON, 3));
        client.pointAliasTo(next);
        assertThat(client.aliasTarget()).contains(next);
        assertThat(client.collection(next).orElseThrow().vectorSizes()).containsEntry(QdrantClient.TEXT, 8);

        assertThat(client("no_such_alias_" + UUID.randomUUID().toString().substring(0, 8), KEY).aliasTarget()).isEmpty();
    }

    /** 7절의 "확인할 동작": text 로 만든 포인트에 frame 을 update_vectors 로 붙여도 text·payload 가 그대로. */
    @Test
    void updateVectorsKeepsTheOtherVectorsAndPayload() {
        client.upsert(point("e-1", "cam-1", T0), Map.of(QdrantClient.TEXT, new float[] {0.6f, 0.8f, 0f, 0f}));

        client.updateVectors("e-1", Map.of(QdrantClient.FRAME, new float[] {0f, 0f, 1f}));

        StoredPoint p = client.retrieve("e-1").orElseThrow();
        assertThat(p.vectors()).containsOnlyKeys(QdrantClient.TEXT, QdrantClient.FRAME);
        assertThat(p.vectors().get(QdrantClient.TEXT)).containsExactly(new float[] {0.6f, 0.8f, 0f, 0f}, within(1e-5f));
        assertThat(p.vectors().get(QdrantClient.FRAME)).containsExactly(new float[] {0f, 0f, 1f}, within(1e-5f));
        assertThat(p.payload()).containsEntry("event_id", "e-1").containsEntry("camera_id", "cam-1")
                .containsEntry("hour_kst", 21).containsEntry("type", 2).containsEntry("class_id", 0)
                .containsEntry("episode_key", "e-1");
        assertThat(((Number) p.payload().get("wall_time_ms")).longValue()).isEqualTo(T0.toEpochMilli());
    }

    /** upsert 는 같은 이벤트면 같은 포인트(UUIDv5) — 멱등. 대신 포인트 전체를 바꾸므로 최초 쓰기에만 쓴다. */
    @Test
    void upsertIsIdempotentAndReplacesThePoint() {
        IndexPoint p = point("e-1", "cam-1", T0);
        client.upsert(p, Map.of(QdrantClient.TEXT, new float[] {1f, 0f, 0f, 0f}, QdrantClient.FRAME, new float[] {1f, 0f, 0f}));
        client.upsert(p, Map.of(QdrantClient.TEXT, new float[] {0f, 1f, 0f, 0f}));

        assertThat(client.count(SearchFilter.cameras(Set.of("cam-1")))).isEqualTo(1);
        StoredPoint stored = client.retrieve("e-1").orElseThrow();
        assertThat(stored.vectors()).containsOnlyKeys(QdrantClient.TEXT);   // frame 이 사라졌다 → 이후 쓰기는 update_vectors
        assertThat(stored.vectors().get(QdrantClient.TEXT)).containsExactly(new float[] {0f, 1f, 0f, 0f}, within(1e-5f));
    }

    /** 장부와 Qdrant 가 어긋난 경우(볼륨 유실 등): 단위 5 가 resetPoint 로 처리할 수 있게 구분된 예외. */
    @Test
    void updatingAMissingPointIsPointNotFound() {
        assertThatThrownBy(() -> client.updateVectors("never-written", Map.of(QdrantClient.FRAME, new float[] {1f, 0f, 0f})))
                .isInstanceOf(RagDependencyException.PointNotFound.class);

        // alias 자체가 없으면 포인트 리셋으로 고쳐지지 않는다 → 일반 실패
        QdrantClient noAlias = client("missing_alias_" + UUID.randomUUID().toString().substring(0, 8), KEY);
        assertThatThrownBy(() -> noAlias.updateVectors("e-1", Map.of(QdrantClient.FRAME, new float[] {1f, 0f, 0f})))
                .isInstanceOf(RagDependencyException.class)
                .isNotInstanceOf(RagDependencyException.PointNotFound.class);
    }

    @Test
    void filtersIsolateCamerasTimeHoursAndIds() {
        Instant evening = T0;                                  // 21:00 KST
        Instant dawn = Instant.parse("2026-11-20T19:30:00Z");  // 11/21 04:30 KST
        upsertText("mine-evening", "cam-1", evening, new float[] {1f, 0f, 0f, 0f});
        upsertText("mine-dawn", "cam-1", dawn, new float[] {0.8f, 0.6f, 0f, 0f});
        upsertText("mine-cam2", "cam-2", evening, new float[] {0.6f, 0.8f, 0f, 0f});
        upsertText("someone-else", "cam-x", evening, new float[] {1f, 0f, 0f, 0f});   // 가장 비슷하지만 남의 카메라

        float[] q = {1f, 0f, 0f, 0f};
        Set<String> mine = Set.of("cam-1", "cam-2");

        assertThat(ids(search(q, SearchFilter.cameras(mine)))).containsExactly("mine-evening", "mine-dawn", "mine-cam2");
        assertThat(ids(search(q, SearchFilter.cameras(Set.of("cam-2"))))).containsExactly("mine-cam2");
        // 날짜 범위 [from, to)
        assertThat(ids(search(q, new SearchFilter(mine, dawn.toEpochMilli(), null, null, null))))
                .containsExactly("mine-dawn");
        assertThat(ids(search(q, new SearchFilter(mine, null, dawn.toEpochMilli(), null, null))))
                .containsExactly("mine-evening", "mine-cam2");
        // 시간대 (KST 시)
        assertThat(ids(search(q, new SearchFilter(mine, null, null, Set.of(0, 1, 2, 3, 4, 5), null))))
                .containsExactly("mine-dawn");
        // 사람 조건으로 푼 이벤트 id (has_id) — 남의 이벤트 id 를 넣어도 카메라 필터가 막는다
        assertThat(ids(search(q, new SearchFilter(mine, null, null, null, Set.of("mine-cam2", "someone-else")))))
                .containsExactly("mine-cam2");
        assertThat(client.count(new SearchFilter(mine, null, null, Set.of(21), null))).isEqualTo(2);
    }

    /** 검색 조건 필터(12-08): 종류 → payload type match any, 주체 → class_id match any. 카메라 조건은 그대로 함께 걸린다. */
    @Test
    void typeAndSubjectConditionsFilterOnThePayload() {
        client.upsert(IndexPoint.of("fall-person", "cam-1", T0, 2, 0, "fall-person"), Map.of(QdrantClient.TEXT, new float[] {1f, 0f, 0f, 0f}));
        client.upsert(IndexPoint.of("stay-person", "cam-1", T0, 1, 0, "ep-1"), Map.of(QdrantClient.TEXT, new float[] {0.9f, 0.1f, 0f, 0f}));
        client.upsert(IndexPoint.of("stay-cat", "cam-1", T0, 1, 15, "ep-2"), Map.of(QdrantClient.TEXT, new float[] {0.8f, 0.2f, 0f, 0f}));
        client.upsert(IndexPoint.of("stay-elsewhere", "cam-x", T0, 1, 15, "ep-3"), Map.of(QdrantClient.TEXT, new float[] {1f, 0f, 0f, 0f}));
        float[] q = {1f, 0f, 0f, 0f};
        Set<String> mine = Set.of("cam-1");

        assertThat(ids(search(q, new SearchFilter(mine, null, null, null, null, Set.of(1), null))))
                .containsExactly("stay-person", "stay-cat");                                   // 머무는 → 넘어짐 없음
        assertThat(ids(search(q, new SearchFilter(mine, null, null, null, null, Set.of(1, 2), null))))
                .containsExactly("fall-person", "stay-person", "stay-cat");
        assertThat(ids(search(q, new SearchFilter(mine, null, null, null, null, null, Set.of(15)))))
                .containsExactly("stay-cat");                                                  // 남의 카메라 고양이는 없음
        assertThat(ids(search(q, new SearchFilter(mine, null, null, null, Set.of("stay-person", "stay-cat"), Set.of(1),
                Set.of(0))))).containsExactly("stay-person");                                  // has_id ∧ type ∧ class_id
    }

    @Test
    @SuppressWarnings("unchecked")
    void theFilterJsonCarriesTypeAndClassIdOnlyWhenAsked() {
        Map<String, Object> plain = new SearchFilter(Set.of("cam-1"), null, null, null, null).toJson();
        assertThat((List<Object>) plain.get("must")).hasSize(1);
        assertThat(new SearchFilter(Set.of("cam-1"), null, null, null, null, Set.of(), Set.of()).toJson()).isEqualTo(plain);

        List<Object> must = (List<Object>) new SearchFilter(Set.of("cam-1"), null, null, null, null, Set.of(3, 1), Set.of(16))
                .toJson().get("must");
        assertThat(must).containsExactly(
                Map.of("key", "camera_id", "match", Map.of("any", List.of("cam-1"))),
                Map.of("key", "type", "match", Map.of("any", List.of(1, 3))),
                Map.of("key", "class_id", "match", Map.of("any", List.of(16))));
    }

    @Test
    void batchQueryReturnsPerSignalCosineAndSkipsPointsWithoutThatVector() {
        client.upsert(point("with-frame", "cam-1", T0),
                Map.of(QdrantClient.TEXT, new float[] {0f, 1f, 0f, 0f}, QdrantClient.FRAME, new float[] {1f, 0f, 0f}));
        upsertText("text-only", "cam-1", T0.minusSeconds(60), new float[] {1f, 0f, 0f, 0f});
        SearchFilter f = SearchFilter.cameras(Set.of("cam-1"));

        List<List<ScoredPoint>> results = client.queryBatch(List.of(
                new VectorQuery(QdrantClient.TEXT, new float[] {1f, 0f, 0f, 0f}, f, 50),
                new VectorQuery(QdrantClient.FRAME, new float[] {0.6f, 0.8f, 0f}, f, 50)));

        assertThat(results).hasSize(2);
        List<ScoredPoint> text = results.get(0);
        assertThat(ids(text)).containsExactly("text-only", "with-frame");
        assertThat(text.get(0).score()).isCloseTo(1.0, within(1e-4));
        assertThat(text.get(1).score()).isCloseTo(0.0, within(1e-4));
        assertThat(text.get(0).episodeKey()).isEqualTo("text-only");
        List<ScoredPoint> frame = results.get(1);
        assertThat(ids(frame)).containsExactly("with-frame");       // frame 벡터가 없는 포인트는 안 나온다
        assertThat(frame.get(0).score()).isCloseTo(0.6, within(1e-4));
    }

    /** 대표 프레임 교체(6-2 리뷰): 옛 이미지 벡터만 지우고 text·payload 는 보존. 없는 이름·없는 포인트도 성공. */
    @Test
    void deleteVectorsRemovesOnlyTheNamedVectors() {
        client.upsert(point("e-1", "cam-1", T0), Map.of(QdrantClient.TEXT, new float[] {0.6f, 0.8f, 0f, 0f},
                QdrantClient.FRAME, new float[] {0f, 0f, 1f}, QdrantClient.PERSON, new float[] {0f, 1f, 0f}));

        client.deleteVectors("e-1", List.of(QdrantClient.PERSON));
        assertThat(client.retrieve("e-1").orElseThrow().vectors()).containsOnlyKeys(QdrantClient.TEXT, QdrantClient.FRAME);

        client.deleteVectors("e-1", List.of(QdrantClient.FRAME, QdrantClient.PERSON));   // person 은 이미 없음
        StoredPoint p = client.retrieve("e-1").orElseThrow();
        assertThat(p.vectors()).containsOnlyKeys(QdrantClient.TEXT);
        assertThat(p.payload()).containsEntry("event_id", "e-1");

        client.deleteVectors("never-written", List.of(QdrantClient.FRAME));             // 지울 포인트 없음 = 성공
    }

    @Test
    void deleteIsIdempotent() {
        upsertText("e-1", "cam-1", T0, new float[] {1f, 0f, 0f, 0f});

        client.delete("e-1");
        client.delete("e-1");

        assertThat(client.retrieve("e-1")).isEmpty();
        assertThat(client.count(SearchFilter.cameras(Set.of("cam-1")))).isZero();
    }

    @Test
    void wrongApiKeyIsRejectedWithoutLeakingIt() {
        QdrantClient wrong = client(client.alias(), "not-the-key");

        assertThatThrownBy(wrong::aliasTarget)
                .isInstanceOfSatisfying(RagDependencyException.class, e -> {
                    assertThat(e.status()).isIn(401, 403);
                    assertThat(e.getMessage()).doesNotContain("not-the-key").doesNotContain(KEY);
                });
    }

    // ---------------------------------------------------------------- helpers

    private static QdrantClient client(String alias, String key) {
        URI url = URI.create("http://" + QDRANT.getHost() + ":" + QDRANT.getMappedPort(6333));
        return QdrantClient.create(new RagProperties.Qdrant(url, key, alias, Duration.ofSeconds(2), Duration.ofSeconds(10)));
    }

    private static IndexPoint point(String eventId, String cameraId, Instant at) {
        return IndexPoint.of(eventId, cameraId, at, 2, 0, eventId);
    }

    private void upsertText(String eventId, String cameraId, Instant at, float[] text) {
        client.upsert(point(eventId, cameraId, at), Map.of(QdrantClient.TEXT, text));
    }

    private List<ScoredPoint> search(float[] q, SearchFilter filter) {
        return client.queryBatch(List.of(new VectorQuery(QdrantClient.TEXT, q, filter, 50))).get(0);
    }

    private static List<String> ids(List<ScoredPoint> points) {
        return points.stream().map(ScoredPoint::eventId).toList();
    }
}
