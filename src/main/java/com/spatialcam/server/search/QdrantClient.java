package com.spatialcam.server.search;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.client.ClientHttpResponse;
import org.springframework.web.client.RestClient;

/**
 * Qdrant REST 클라이언트(rag_design 7절). 컬렉션은 alias 로만 다룬다 — 실제 컬렉션은 events_v{n}, 모델·차원을 바꾸면 새
 * 컬렉션을 채운 뒤 alias 를 옮긴다(9.5).
 *
 * <ul>
 *   <li>point id = UUIDv5(고정 namespace, event_id) — 결정적이라 upsert 가 멱등이고 재인덱싱해도 같은 포인트.</li>
 *   <li>최초 쓰기 = {@link #upsert}(payload + 가진 벡터, 포인트 전체 교체), 이후 = {@link #updateVectors}(이름 붙은 벡터만
 *       교체, 나머지 보존). 포인트가 없으면 update 는 {@link RagDependencyException.PointNotFound}.</li>
 *   <li>쓰기는 wait=true — 반환 시점에 검색에 보인다. 그래야 "Qdrant 성공 후 장부 기록" 순서가 의미를 가진다.</li>
 *   <li>payload 는 필터용 불변 값만(이름·태그·프로필 id 없음, 3절).</li>
 *   <li>모든 검색은 {@link SearchFilter} 를 거치고, 필터는 카메라 목록 없이는 만들 수 없다 — 소유자 격리를 빠뜨린 질의가
 *       코드로 표현되지 않게(12절).</li>
 *   <li>실패는 {@link RagDependencyException}: 상태 코드·작업 이름만, 요청·응답 본문과 API key 는 넣지 않는다.</li>
 * </ul>
 */
public class QdrantClient {

    static final String SERVICE = "qdrant";

    /** 이벤트 → 포인트 id 의 namespace. 바꾸면 모든 포인트 id 가 바뀐다(= 전체 재구축). */
    static final UUID POINT_NAMESPACE = UUID.fromString("3f6c2a1e-9b7d-5e41-8a2f-5c0d7e9b1a64");

    public static final String TEXT = "text";
    public static final String FRAME = "frame";
    public static final String PERSON = "person";

    static final ZoneId KST = ZoneId.of("Asia/Seoul");

    /** 오류 응답에서 "포인트 없음" 을 가려내려고 읽는 최대 바이트 — 내용은 분류에만 쓰고 어디에도 남기지 않는다. */
    private static final int ERROR_PEEK_BYTES = 2048;

    /** 포인트 하나의 payload (전부 이벤트 생성 후 불변, 7절 표). */
    public record IndexPoint(String eventId, String cameraId, long wallTimeMs, int hourKst, int type, int classId,
                             String episodeKey) {

        /** hour_kst 는 Asia/Seoul 기준 시(0–23) — "새벽에" 같은 날짜 없는 시간대 질의용. */
        public static IndexPoint of(String eventId, String cameraId, Instant wallTime, int type, int classId,
                                    String episodeKey) {
            return new IndexPoint(eventId, cameraId, wallTime.toEpochMilli(), wallTime.atZone(KST).getHour(), type,
                    classId, episodeKey);
        }

        Map<String, Object> payload() {
            Map<String, Object> p = new LinkedHashMap<>();
            p.put("event_id", eventId);
            p.put("camera_id", cameraId);
            p.put("wall_time_ms", wallTimeMs);
            p.put("hour_kst", hourKst);
            p.put("type", type);
            p.put("class_id", classId);
            p.put("episode_key", episodeKey);
            return p;
        }
    }

    /**
     * 검색 필터. 카메라 목록은 필수(비면 만들 수 없다 — 카메라가 없는 사용자는 Qdrant 를 부르지 말고 빈 결과).
     *
     * @param cameraIds 소유자의 카메라 (Postgres 에서 매 요청 뽑은 것, 클라이언트 입력 아님)
     * @param fromMs    wall_time_ms 하한(포함), 없으면 null
     * @param toMs      wall_time_ms 상한(제외), 없으면 null
     * @param hoursKst  hour_kst 허용 값(자정을 넘는 시간대도 값 목록으로), 없으면 null
     * @param eventIds  이 이벤트들만 (사람·위치 조건, 6-3·12-08 — Postgres 에서 푼 이벤트 id → has_id), 없으면 null
     * @param types     payload type 허용 값(이벤트 종류 조건, 검색 조건 필터 12-08 — proto EventType 숫자), 없으면 null
     * @param classIds  payload class_id 허용 값(주체 조건 — COCO id), 없으면 null
     */
    public record SearchFilter(Set<String> cameraIds, Long fromMs, Long toMs, Set<Integer> hoursKst,
                               Set<String> eventIds, Set<Integer> types, Set<Integer> classIds) {

        public SearchFilter {
            if (cameraIds == null || cameraIds.isEmpty()) {
                throw new IllegalArgumentException("camera filter is required (owner isolation)");
            }
            cameraIds = Set.copyOf(cameraIds);
            hoursKst = hoursKst == null ? null : Set.copyOf(hoursKst);
            eventIds = eventIds == null ? null : Set.copyOf(eventIds);
            types = types == null || types.isEmpty() ? null : Set.copyOf(types);
            classIds = classIds == null || classIds.isEmpty() ? null : Set.copyOf(classIds);
        }

        /** 종류·주체 조건 없이(이 기능 이전의 모양). */
        public SearchFilter(Set<String> cameraIds, Long fromMs, Long toMs, Set<Integer> hoursKst, Set<String> eventIds) {
            this(cameraIds, fromMs, toMs, hoursKst, eventIds, null, null);
        }

        public static SearchFilter cameras(Set<String> cameraIds) {
            return new SearchFilter(cameraIds, null, null, null, null);
        }

        Map<String, Object> toJson() {
            List<Object> must = new ArrayList<>();
            must.add(Map.of("key", "camera_id", "match", Map.of("any", List.copyOf(cameraIds))));
            if (fromMs != null || toMs != null) {
                Map<String, Object> range = new LinkedHashMap<>();
                if (fromMs != null) {
                    range.put("gte", fromMs);
                }
                if (toMs != null) {
                    range.put("lt", toMs);
                }
                must.add(Map.of("key", "wall_time_ms", "range", range));
            }
            if (hoursKst != null) {
                must.add(Map.of("key", "hour_kst", "match", Map.of("any", List.copyOf(hoursKst))));
            }
            if (eventIds != null) {
                must.add(Map.of("has_id", eventIds.stream().map(id -> pointId(id).toString()).toList()));
            }
            if (types != null) {
                must.add(Map.of("key", "type", "match", Map.of("any", types.stream().sorted().toList())));
            }
            if (classIds != null) {
                must.add(Map.of("key", "class_id", "match", Map.of("any", classIds.stream().sorted().toList())));
            }
            return Map.of("must", must);
        }
    }

    /** 한 신호의 검색 (같은 batch 안에서 신호마다 하나). */
    public record VectorQuery(String using, float[] vector, SearchFilter filter, int limit) {
    }

    /** 검색 결과 하나. score = 그 신호의 원래 cosine (임계 판정·RRF 입력, 8.3). */
    public record ScoredPoint(String eventId, double score, String episodeKey) {
    }

    /** 저장된 포인트 (진단·테스트용 조회). */
    public record StoredPoint(Map<String, Object> payload, Map<String, float[]> vectors) {
    }

    /** 컬렉션 설정: 이름 붙은 벡터 → 차원, payload 인덱스가 걸린 필드. */
    public record CollectionInfo(String name, Map<String, Integer> vectorSizes, Set<String> payloadIndexes) {
    }

    private final RestClient http;
    private final String alias;

    QdrantClient(RestClient http, String alias) {
        this.http = http;
        this.alias = alias;
    }

    public static QdrantClient create(RagProperties.Qdrant p) {
        RestClient.Builder b = RagHttp.builder(p.url(), p.connectTimeout(), p.readTimeout());
        if (p.apiKey() != null && !p.apiKey().isEmpty()) {
            b.defaultHeader("api-key", p.apiKey());
        }
        return new QdrantClient(b.build(), p.alias());
    }

    public String alias() {
        return alias;
    }

    /** event_id → point id (UUIDv5, RFC 4122 4.3). */
    public static UUID pointId(String eventId) {
        return uuid5(POINT_NAMESPACE, eventId);
    }

    static UUID uuid5(UUID namespace, String name) {
        byte[] hash;
        try {
            MessageDigest sha1 = MessageDigest.getInstance("SHA-1");
            sha1.update(toBytes(namespace));
            sha1.update(name.getBytes(StandardCharsets.UTF_8));
            hash = sha1.digest();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-1 is required by every JVM", e);
        }
        hash[6] = (byte) ((hash[6] & 0x0f) | 0x50);   // version 5
        hash[8] = (byte) ((hash[8] & 0x3f) | 0x80);   // RFC 4122 variant
        long msb = 0;
        long lsb = 0;
        for (int i = 0; i < 8; i++) {
            msb = (msb << 8) | (hash[i] & 0xff);
            lsb = (lsb << 8) | (hash[i + 8] & 0xff);
        }
        return new UUID(msb, lsb);
    }

    private static byte[] toBytes(UUID u) {
        byte[] b = new byte[16];
        long msb = u.getMostSignificantBits();
        long lsb = u.getLeastSignificantBits();
        for (int i = 0; i < 8; i++) {
            b[i] = (byte) (msb >>> (8 * (7 - i)));
            b[i + 8] = (byte) (lsb >>> (8 * (7 - i)));
        }
        return b;
    }

    // ---------------------------------------------------------------- 컬렉션·alias

    /** alias 가 가리키는 실제 컬렉션 이름. alias 가 없으면 empty. */
    public Optional<String> aliasTarget() {
        Map<String, Object> body = json("get", "list-aliases", "/aliases", null);
        if (!(result(body, "list-aliases") instanceof Map<?, ?> r) || !(r.get("aliases") instanceof List<?> aliases)) {
            throw RagHttp.malformed(SERVICE, "list-aliases");
        }
        for (Object a : aliases) {
            if (a instanceof Map<?, ?> m && alias.equals(m.get("alias_name")) && m.get("collection_name") instanceof String c) {
                return Optional.of(c);
            }
        }
        return Optional.empty();
    }

    /** 컬렉션의 이름 붙은 벡터 차원. 컬렉션이 없으면 empty. */
    public Optional<CollectionInfo> collection(String name) {
        Map<String, Object> body = RagHttp.call(SERVICE, "get-collection", () -> http.get()
                .uri("/collections/{name}", name)
                .exchange((req, res) -> {
                    if (res.getStatusCode().value() == HttpStatus.NOT_FOUND.value()) {
                        return null;
                    }
                    if (res.getStatusCode().isError()) {
                        throw new RagDependencyException(SERVICE, "get-collection", res.getStatusCode().value());
                    }
                    return res.bodyTo(RagHttp.JSON_OBJECT);
                }));
        if (body == null) {
            return Optional.empty();
        }
        Object vectors = path(result(body, "get-collection"), "config", "params", "vectors");
        if (!(vectors instanceof Map<?, ?> named)) {
            throw RagHttp.malformed(SERVICE, "get-collection");
        }
        Map<String, Integer> sizes = new LinkedHashMap<>();
        named.forEach((k, v) -> {
            if (v instanceof Map<?, ?> cfg && cfg.get("size") instanceof Number n) {
                sizes.put(String.valueOf(k), n.intValue());
            }
        });
        Set<String> indexed = new java.util.TreeSet<>();
        if (path(result(body, "get-collection"), "payload_schema") instanceof Map<?, ?> schema) {
            schema.keySet().forEach(k -> indexed.add(String.valueOf(k)));
        }
        return Optional.of(new CollectionInfo(name, Map.copyOf(sizes), Set.copyOf(indexed)));
    }

    /**
     * 새 컬렉션: text / frame / person 이름 붙은 벡터(Cosine) + payload 인덱스({@link #ensurePayloadIndexes}).
     * alias 는 옮기지 않는다({@link #pointAliasTo}).
     *
     * @param vectorSizes 이름 → 차원 (임베딩 서비스 /health 에서 읽은 값)
     */
    public void createCollection(String name, Map<String, Integer> vectorSizes) {
        Map<String, Object> vectors = new LinkedHashMap<>();
        vectorSizes.forEach((k, size) -> vectors.put(k, Map.of("size", size, "distance", "Cosine")));
        json("put", "create-collection", "/collections/" + name, Map.of("vectors", vectors));
        ensurePayloadIndexes(name);
    }

    /**
     * payload 인덱스를 (다시) 만든다 — 멱등(같은 스키마로 다시 PUT 해도 성공). 컬렉션 생성은 됐는데 인덱스 생성이 실패했거나
     * 생성 요청이 timeout 이었는데 실제로는 만들어진 경우에도 다음 초기화가 인덱스를 채우도록, 워커는 매 초기화에서 부른다.
     * camera_id: 모든 질의에 걸리는 소유자 필터 — tenant 인덱스. wall_time_ms: 날짜 범위(range). hour_kst·type·class_id: 값 목록.
     */
    public void ensurePayloadIndexes(String name) {
        index(name, "camera_id", Map.of("type", "keyword", "is_tenant", true));
        index(name, "wall_time_ms", Map.of("type", "integer", "lookup", false, "range", true));
        index(name, "hour_kst", Map.of("type", "integer", "lookup", true, "range", false));
        index(name, "type", Map.of("type", "integer", "lookup", true, "range", false));
        index(name, "class_id", Map.of("type", "integer", "lookup", true, "range", false));
    }

    /** alias 를 이 컬렉션으로 (있으면 옮기고, 없으면 만든다). 한 요청의 actions 라 중간 상태가 보이지 않는다. */
    public void pointAliasTo(String collection) {
        List<Object> actions = new ArrayList<>();
        if (aliasTarget().isPresent()) {
            actions.add(Map.of("delete_alias", Map.of("alias_name", alias)));
        }
        actions.add(Map.of("create_alias", Map.of("collection_name", collection, "alias_name", alias)));
        json("post", "update-aliases", "/collections/aliases", Map.of("actions", actions));
    }

    private void index(String collection, String field, Map<String, Object> schema) {
        json("put", "create-index", "/collections/" + collection + "/index?wait=true",
                Map.of("field_name", field, "field_schema", schema));
    }

    // ---------------------------------------------------------------- 포인트

    /** 포인트 전체를 쓴다(payload + 주어진 벡터). 이미 있으면 통째로 교체 — 최초 쓰기에만 쓴다. */
    public void upsert(IndexPoint point, Map<String, float[]> vectors) {
        requireVectors(vectors);
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("id", pointId(point.eventId()).toString());
        p.put("vector", vectors);
        p.put("payload", point.payload());
        json("put", "upsert", collectionPath("/points?wait=true"), Map.of("points", List.of(p)));
    }

    /**
     * 주어진 이름의 벡터만 교체하고 나머지 벡터·payload 는 보존한다.
     *
     * @throws RagDependencyException.PointNotFound 포인트가 없음 → 장부 resetPoint 후 upsert
     */
    public void updateVectors(String eventId, Map<String, float[]> vectors) {
        requireVectors(vectors);
        Map<String, Object> p = Map.of("id", pointId(eventId).toString(), "vector", vectors);
        RagHttp.call(SERVICE, "update-vectors", () -> http.put()
                .uri(collectionPath("/points/vectors?wait=true"))
                .contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("points", List.of(p)))
                .retrieve()
                .onStatus(HttpStatusCode::isError, (req, res) -> {
                    int status = res.getStatusCode().value();
                    if (status == HttpStatus.NOT_FOUND.value() && mentionsMissingPoint(res)) {
                        throw new RagDependencyException.PointNotFound("update-vectors");
                    }
                    throw new RagDependencyException(SERVICE, "update-vectors", status);
                })
                .toBodilessEntity());
    }

    /**
     * 주어진 이름의 벡터만 지운다(payload·다른 벡터 보존) — 대표 프레임이 바뀌어 옛 frame·person 벡터가 더는 맞지 않을 때.
     * 포인트가 없으면 지울 것도 없으므로 성공(멱등). 포인트에 그 이름의 벡터가 없어도 성공.
     */
    public void deleteVectors(String eventId, List<String> names) {
        if (names == null || names.isEmpty()) {
            return;
        }
        Map<String, Object> body = Map.of("points", List.of(pointId(eventId).toString()), "vector", List.copyOf(names));
        try {
            RagHttp.call(SERVICE, "delete-vectors", () -> http.post()
                    .uri(collectionPath("/points/vectors/delete?wait=true"))
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(body)
                    .retrieve()
                    .onStatus(HttpStatusCode::isError, (req, res) -> {
                        int status = res.getStatusCode().value();
                        if (status == HttpStatus.NOT_FOUND.value() && mentionsMissingPoint(res)) {
                            throw new RagDependencyException.PointNotFound("delete-vectors");
                        }
                        throw new RagDependencyException(SERVICE, "delete-vectors", status);
                    })
                    .toBodilessEntity());
        } catch (RagDependencyException.PointNotFound gone) {
            // 지울 포인트가 없다 — 목적은 이미 이뤄졌다
        }
    }

    /** 포인트 삭제. 없어도 성공(멱등). */
    public void delete(String eventId) {
        json("post", "delete", collectionPath("/points/delete?wait=true"),
                Map.of("points", List.of(pointId(eventId).toString())));
    }

    /** 저장된 포인트(payload + 벡터). 없으면 empty. */
    public Optional<StoredPoint> retrieve(String eventId) {
        Map<String, Object> body = json("post", "retrieve", collectionPath("/points"),
                Map.of("ids", List.of(pointId(eventId).toString()), "with_payload", true, "with_vector", true));
        if (!(result(body, "retrieve") instanceof List<?> points)) {
            throw RagHttp.malformed(SERVICE, "retrieve");
        }
        if (points.isEmpty()) {
            return Optional.empty();
        }
        if (!(points.get(0) instanceof Map<?, ?> point)) {
            throw RagHttp.malformed(SERVICE, "retrieve");
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        if (point.get("payload") instanceof Map<?, ?> pl) {
            pl.forEach((k, v) -> payload.put(String.valueOf(k), v));
        }
        Map<String, float[]> vectors = new LinkedHashMap<>();
        if (point.get("vector") instanceof Map<?, ?> vs) {
            vs.forEach((k, v) -> vectors.put(String.valueOf(k), RagHttp.floats(v, SERVICE, "retrieve")));
        }
        return Optional.of(new StoredPoint(payload, vectors));
    }

    /** 필터에 맞는 포인트 수 (정확히). */
    public long count(SearchFilter filter) {
        Map<String, Object> body = json("post", "count", collectionPath("/points/count"),
                Map.of("filter", filter.toJson(), "exact", true));
        if (!(result(body, "count") instanceof Map<?, ?> r) || !(r.get("count") instanceof Number n)) {
            throw RagHttp.malformed(SERVICE, "count");
        }
        return n.longValue();
    }

    /**
     * 신호별 검색을 한 번의 왕복으로(8.2 3단계). 결과는 질의 순서대로, 각 목록은 그 신호의 cosine 내림차순.
     * 벡터가 없는 포인트(클립 전 / crop 불가)는 그 신호의 결과에 나오지 않는다.
     */
    public List<List<ScoredPoint>> queryBatch(List<VectorQuery> queries) {
        List<Object> searches = new ArrayList<>(queries.size());
        for (VectorQuery q : queries) {
            Map<String, Object> s = new LinkedHashMap<>();
            s.put("query", q.vector());
            s.put("using", q.using());
            s.put("filter", q.filter().toJson());
            s.put("limit", q.limit());
            s.put("with_payload", List.of("event_id", "episode_key"));
            searches.add(s);
        }
        Map<String, Object> body = json("post", "query-batch", collectionPath("/points/query/batch"),
                Map.of("searches", searches));
        if (!(result(body, "query-batch") instanceof List<?> results) || results.size() != queries.size()) {
            throw RagHttp.malformed(SERVICE, "query-batch");
        }
        List<List<ScoredPoint>> out = new ArrayList<>(results.size());
        for (Object r : results) {
            if (!(r instanceof Map<?, ?> m) || !(m.get("points") instanceof List<?> points)) {
                throw RagHttp.malformed(SERVICE, "query-batch");
            }
            List<ScoredPoint> scored = new ArrayList<>(points.size());
            for (Object p : points) {
                if (!(p instanceof Map<?, ?> pm) || !(pm.get("score") instanceof Number score)
                        || !(pm.get("payload") instanceof Map<?, ?> payload)
                        || !(payload.get("event_id") instanceof String eventId)) {
                    throw RagHttp.malformed(SERVICE, "query-batch");
                }
                scored.add(new ScoredPoint(eventId, score.doubleValue(),
                        payload.get("episode_key") instanceof String k ? k : eventId));
            }
            out.add(List.copyOf(scored));
        }
        return List.copyOf(out);
    }

    // ---------------------------------------------------------------- HTTP

    private String collectionPath(String suffix) {
        return "/collections/" + alias + suffix;
    }

    private Map<String, Object> json(String method, String operation, String uri, Object body) {
        return RagHttp.call(SERVICE, operation, () -> {
            RestClient.RequestBodySpec spec = http.method(org.springframework.http.HttpMethod.valueOf(method.toUpperCase()))
                    .uri(uri);
            if (body != null) {
                spec.contentType(MediaType.APPLICATION_JSON).body(body);
            }
            return spec.retrieve()
                    .onStatus(HttpStatusCode::isError, (req, res) -> {
                        throw new RagDependencyException(SERVICE, operation, res.getStatusCode().value());
                    })
                    .body(RagHttp.JSON_OBJECT);
        });
    }

    private static Object result(Map<String, Object> body, String operation) {
        if (body == null || !body.containsKey("result")) {
            throw RagHttp.malformed(SERVICE, operation);
        }
        return body.get("result");
    }

    private static Object path(Object node, String... keys) {
        Object cur = node;
        for (String k : keys) {
            if (!(cur instanceof Map<?, ?> m)) {
                return null;
            }
            cur = m.get(k);
        }
        return cur;
    }

    private static void requireVectors(Map<String, float[]> vectors) {
        Objects.requireNonNull(vectors, "vectors");
        if (vectors.isEmpty()) {
            throw new IllegalArgumentException("at least one named vector is required");
        }
    }

    /** Qdrant 의 "포인트 없음" 404 인지 (컬렉션 없음 404 와 구분). 본문은 분류에만 쓰고 버린다. */
    private static boolean mentionsMissingPoint(ClientHttpResponse res) {
        try (InputStream in = res.getBody()) {
            String head = new String(in.readNBytes(ERROR_PEEK_BYTES), StandardCharsets.UTF_8);
            return head.contains("No point with id");
        } catch (IOException e) {
            return false;
        }
    }
}
