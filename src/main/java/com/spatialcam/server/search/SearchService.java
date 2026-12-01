package com.spatialcam.server.search;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

import jakarta.annotation.PreDestroy;

import com.spatialcam.server.common.InvalidRequestException;
import com.spatialcam.server.event.EventFeedService;
import com.spatialcam.server.event.EventFeedService.EventResult;
import com.spatialcam.server.search.QdrantClient.ScoredPoint;
import com.spatialcam.server.search.QdrantClient.SearchFilter;
import com.spatialcam.server.search.QdrantClient.VectorQuery;

/**
 * 자연어 검색 (REQ-03, rag_design 8.2). 파싱 → 소유 카메라 → (의미 문장이 있으면) 질의 임베딩 + Qdrant → RRF → episode 접기 →
 * 피드와 같은 모양으로 표시 정보. 6-2 범위: text + frame + person 세 신호(같은 필터, 서버 RRF) + 시간 필터 + 카메라 격리 + 접기 +
 * 필터만 질의. 사람 조건·임계는 6-3, 임계 보정은 6-4.
 * <p><b>이미지 신호(6-2)</b>: 질의 텍스트를 CLIP 텍스트 인코더로도 임베딩해 frame·person 벡터와 비교한다. text 질의 임베딩과
 * <b>병렬</b>(서비스는 모델별 lock 이라 두 호출이 겹친다). CLIP 질의만 실패하면 <b>텍스트만으로 계속</b>(사용자 결정 2026-12-01 —
 * 이미지 신호 하나 때문에 검색 전체를 503 으로 막지 않는다), text 질의·Qdrant 가 실패하면 지금처럼 503.
 *
 * <ul>
 *   <li><b>격리</b>: 카메라 목록은 매 요청 Postgres 에서(클라이언트 입력 아님) → {@link SearchFilter}(카메라 없이는 만들 수
 *       없다). 표시 단계({@link EventFeedService#byIds})가 소유를 한 번 더 확인한다.</li>
 *   <li><b>상태(결정 B, 2026-11-30 수정)</b>: 검색을 막는 것은 rag.enabled=false 하나뿐(503 search-disabled). 그 밖에는
 *       인덱서 상태({@link RagStatus})와 무관하게 요청마다 시도한다 — 필터만 질의는 Postgres 라 항상 되고, 의미 검색은 그 요청의
 *       임베딩·Qdrant 호출이 실패하면(장애, 컬렉션 준비 전, 질의 벡터 차원 ≠ 컬렉션 차원 → Qdrant 400) 그 요청만 503
 *       search-unavailable. 인덱싱이 멈춰도(차원 불일치 포기) 이미 색인된 이벤트 검색은 계속된다.</li>
 *   <li><b>임계</b>: 보정 전이라 τ = 0 (8.3) — 결과가 있으면 보여 준다. noMatch 는 결과가 비었을 때. 의미 문장도 시간 조건도
 *       없는 질의("?", 남은 말이 조사뿐)는 결과 없음 — 피드처럼 최신 10건을 주지 않는다.</li>
 *   <li><b>개인정보</b>: 검색어 원문·남은 문장은 로그에 남기지 않는다. 길이·해석된 조건 종류·결과 수·지연만(12절).
 *       503 의 원인(서비스·작업·상태 코드)은 WARN 로그로만, 응답 detail 은 고정 문구.</li>
 *   <li>한계: 요청 본문 크기 제한은 6-4(nginx). 질의 길이 상한(200자)은 여기서 code point 로.</li>
 * </ul>
 */
@Service
public class SearchService {

    private static final Logger log = LoggerFactory.getLogger(SearchService.class);

    static final int MAX_QUERY_LENGTH = 200;
    /** 화면에 보여 줄 결과 수 N (8.2, 미결 6). */
    static final int RESULT_LIMIT = 10;
    /** 신호별 후보 수 (8.2 — limit 50). 접기·소유 재확인 뒤에도 N 개가 남도록 후보 전체를 넘긴다. */
    static final int CANDIDATES = 50;
    /** RRF k (2절 8번). */
    static final int RRF_K = 60;

    /** CLIP 질의 임베딩을 병렬로 돌리는 스레드 수 — 동시 질의가 이보다 많으면 줄을 선다(임베딩 서비스가 어차피 모델별 lock). */
    static final int CLIP_QUERY_THREADS = 8;
    /** CLIP 질의를 기다리는 상한 — 임베딩 질의 timeout(1.5 s)에 줄 선 시간 여유. 넘으면 텍스트만으로 계속. */
    static final long CLIP_QUERY_WAIT_MS = 2000;
    /** 질의 신호 이름(Qdrant 벡터 이름과 같다) — fuse 의 matchedBy. */
    static final List<String> ALL_SIGNALS = List.of(QdrantClient.TEXT, QdrantClient.FRAME, QdrantClient.PERSON);

    static final String DISABLED_DETAIL = "search is disabled";
    static final String UNAVAILABLE_DETAIL = "search is temporarily unavailable";

    /**
     * 검색 응답.
     *
     * @param noMatch 보여 줄 결과가 없다 — 화면이 "관련 영상을 찾을 수 없습니다" 를 띄운다(에러 아님)
     */
    public record Result(ParsedQuery parsed, boolean noMatch, List<Item> items) {
    }

    /**
     * 결과 하나 — 피드 항목 + 검색 정보.
     *
     * @param score      RRF 점수(신호별 순위 합). 필터만 질의면 null
     * @param matchedBy  이 결과를 낸 신호들("text", 6-2 부터 "frame"/"person"). 필터만 질의면 빈 목록
     * @param episodeKey 접기 키 — 같은 체류(STARTED~ENDED)는 하나로 접혀 대표 1건만 나온다
     */
    public record Item(EventResult event, Double score, List<String> matchedBy, String episodeKey) {
    }

    private final QueryParser parser;
    private final SearchStore store;
    private final EventFeedService feed;
    private final RagProperties properties;
    private final ObjectProvider<EmbeddingClient> embedding;
    private final ObjectProvider<QdrantClient> qdrant;
    /** 관찰용(로그)만 — 검색을 막는 데 쓰지 않는다. */
    private final ObjectProvider<RagStatus> status;
    private final ExecutorService clipQueries = Executors.newFixedThreadPool(CLIP_QUERY_THREADS, r -> {
        Thread t = new Thread(r, "search-clip-query");
        t.setDaemon(true);
        return t;
    });
    /** CLIP 질의의 연속 실패 수 — 첫 번째만 WARN, 회복 시 INFO 1회(degrade 는 응답에 드러나지 않으므로 로그로 남긴다). */
    private final AtomicInteger clipFailures = new AtomicInteger();

    public SearchService(QueryParser parser, SearchStore store, EventFeedService feed, RagProperties properties,
                         ObjectProvider<EmbeddingClient> embedding, ObjectProvider<QdrantClient> qdrant,
                         ObjectProvider<RagStatus> status) {
        this.parser = parser;
        this.store = store;
        this.feed = feed;
        this.properties = properties;
        this.embedding = embedding;
        this.qdrant = qdrant;
        this.status = status;
    }

    @PreDestroy
    void shutdown() {
        clipQueries.shutdownNow();
    }

    /** 검색 기능이 켜져 있는가(rag.enabled). 인덱서 상태와 무관 — 상태로 검색을 막지 않는다(2절 22번). */
    public boolean enabled() {
        return properties.enabled();
    }

    /**
     * @param referenceTime 평가 전용 기준 시각(ISO-8601, offset 필수) — eval-mode 일 때만, 아니면 null 이어야 한다
     * @throws InvalidRequestException    빈 질의 / 200자 초과 / referenceTime 형식·허용 위반 (→ 400). 메시지에 질의 내용 없음
     * @throws SearchUnavailableException rag.enabled=false(DISABLED), 그 요청의 임베딩·Qdrant 실패(UNAVAILABLE) (→ 503)
     */
    public Result search(long ownerId, String query, String referenceTime) {
        long started = System.nanoTime();
        String q = validQuery(query);
        Instant reference = reference(referenceTime);
        if (!properties.enabled()) {
            throw new SearchUnavailableException(SearchUnavailableException.Kind.DISABLED, DISABLED_DETAIL);
        }

        ParsedQuery parsed = reference == null ? parser.parse(q) : parser.parse(q, reference);
        Set<String> cameras = store.ownedCameras(ownerId);
        List<Item> items;
        if (cameras.isEmpty() || (parsed.filterOnly() && !parsed.hasTimeCondition())) {
            items = List.of();   // 카메라가 없으면 Qdrant 를 부르지 않는다 / 아무 조건도 없는 질의는 결과 없음
        } else if (parsed.filterOnly()) {
            items = filterOnly(ownerId, cameras, parsed);
        } else {
            items = semantic(ownerId, cameras, parsed);
        }

        RagStatus indexer = status.getIfAvailable();   // 관찰용 — 검색을 막지 않는다
        log.info("search: length={} dateRange={} hours={} semantic={} cameras={} results={} indexer={} took={}ms",
                q.codePointCount(0, q.length()), parsed.hasDateRange(), parsed.hoursKst() != null,
                !parsed.filterOnly(), cameras.size(), items.size(), indexer == null ? "none" : indexer.state(),
                (System.nanoTime() - started) / 1_000_000);
        return new Result(parsed, items.isEmpty(), items);
    }

    /** 파서와 같은 정규화(Unicode 공백 → 공백) 뒤에 비었는지·길이를 본다 — NBSP 만 있는 질의도 빈 질의다. */
    private static String validQuery(String query) {
        String q = query == null ? "" : QueryParser.normalize(query).strip();
        if (q.isEmpty()) {
            throw new InvalidRequestException("query is required");
        }
        if (q.codePointCount(0, q.length()) > MAX_QUERY_LENGTH) {
            throw new InvalidRequestException("query must be at most " + MAX_QUERY_LENGTH + " characters");
        }
        return q;
    }

    /** referenceTime: 평가 모드에서만, offset 이 있는 ISO-8601 만(2절 18번). 운영 계약에 평가 전용 필드를 섞지 않기 위함. */
    private Instant reference(String referenceTime) {
        if (referenceTime == null) {
            return null;
        }
        if (!properties.evalMode()) {
            throw new InvalidRequestException("referenceTime is accepted only in evaluation mode");
        }
        try {
            return OffsetDateTime.parse(referenceTime).toInstant();
        } catch (DateTimeParseException e) {
            throw new InvalidRequestException("referenceTime must be ISO-8601 with a UTC offset (e.g. 2026-11-20T21:00:00+09:00)");
        }
    }

    /**
     * 의미 문장이 있는 질의: text 질의 벡터 ∥ CLIP 질의 벡터 → Qdrant batch 1회(text·frame·person, 같은 필터) → RRF → 접기 →
     * 소유 재확인 → 상위 N. CLIP 질의가 실패·지연되면 text 신호만으로.
     */
    private List<Item> semantic(long ownerId, Set<String> cameras, ParsedQuery parsed) {
        SearchFilter filter = new SearchFilter(cameras,
                parsed.from() == null ? null : parsed.from().toEpochMilli(),
                parsed.to() == null ? null : parsed.to().toEpochMilli(),
                parsed.hoursKst(), null);
        EmbeddingClient embedder = embedding.getObject();
        CompletableFuture<float[]> clip = CompletableFuture.supplyAsync(() -> embedder.embedClipQuery(parsed.text()),
                clipQueries);
        List<String> names;
        List<List<ScoredPoint>> signals;
        Integer queryDim = null;
        try {
            float[] vector = embedder.embedQuery(parsed.text());   // 질의 경로 timeout(1.5 s)
            queryDim = vector.length;
            List<VectorQuery> queries = new ArrayList<>();
            queries.add(new VectorQuery(QdrantClient.TEXT, vector, filter, CANDIDATES));
            float[] clipVector = awaitClip(clip);
            if (clipVector != null) {
                queries.add(new VectorQuery(QdrantClient.FRAME, clipVector, filter, CANDIDATES));
                queries.add(new VectorQuery(QdrantClient.PERSON, clipVector, filter, CANDIDATES));
            }
            names = ALL_SIGNALS.subList(0, queries.size());
            signals = qdrant.getObject().queryBatch(queries);
        } catch (RagDependencyException e) {
            clip.cancel(true);
            failures.failed(e, queryDim);
            throw new SearchUnavailableException(SearchUnavailableException.Kind.UNAVAILABLE, UNAVAILABLE_DETAIL);
        }
        failures.succeeded();
        return present(ownerId, fold(fuse(names, signals)));
    }

    /** CLIP 질의 벡터 — 실패·지연이면 null(텍스트만으로 계속). 연속 실패의 첫 번째만 WARN, 회복 시 INFO(원문 없음). */
    private float[] awaitClip(CompletableFuture<float[]> clip) {
        String reason;
        try {
            float[] v = clip.get(CLIP_QUERY_WAIT_MS, TimeUnit.MILLISECONDS);
            int n = clipFailures.getAndSet(0);
            if (n > 0) {
                log.info("image search signals recovered after {} text-only searches", n);
            }
            return v;
        } catch (ExecutionException e) {
            reason = e.getCause() instanceof RagDependencyException r ? r.getMessage()
                    : e.getCause() == null ? "unknown" : e.getCause().getClass().getSimpleName();
        } catch (TimeoutException e) {
            clip.cancel(true);
            reason = "clip query took longer than " + CLIP_QUERY_WAIT_MS + " ms";
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            clip.cancel(true);
            reason = "interrupted";
        }
        int n = clipFailures.incrementAndGet();
        if (n == 1 || n % FAILURE_SUMMARY_EVERY == 0) {
            log.warn("image search signals unavailable ({} in a row), searching with text only: {}", n, reason);
        } else {
            log.debug("image search signals unavailable ({} in a row): {}", n, reason);
        }
        return null;
    }

    /**
     * 의미 검색의 의존 실패 로그(응답은 항상 503 search-unavailable 고정 문구). 장애 동안 요청마다 로그가 넘치지 않게 연속 실패의
     * 첫 번째만 WARN(일시 장애) 또는 ERROR(요청 거부)로 남기고, 이후는 DEBUG 로 세다가 {@value #FAILURE_SUMMARY_EVERY}번째마다
     * 요약, 다음 성공에서 INFO 1회로 회복을 알린다. 메시지는 RagDependencyException 의 서비스·작업·상태 코드뿐 — 질의 원문 없음.
     *
     * <p>요청 거부(HTTP 4xx, 404·408·429 제외)는 서비스 장애가 아니라 우리 쪽 문제일 가능성이 크다(질의 벡터 차원 ≠ 컬렉션,
     * 필터 JSON 오류, text 벡터가 없는 예전 컬렉션) → ERROR 로 올리고 질의 벡터 차원(사용자 데이터 아님)을 같이 남긴다.
     * 404(컬렉션·alias 없음), 408·429, 5xx, IO 는 일시 장애로 본다.
     */
    final class FailureLog {

        private final java.util.concurrent.atomic.AtomicInteger outages = new java.util.concurrent.atomic.AtomicInteger();
        private final java.util.concurrent.atomic.AtomicInteger rejections = new java.util.concurrent.atomic.AtomicInteger();

        void failed(RagDependencyException e, Integer queryDim) {
            boolean rejected = e.reason() == RagDependencyException.Reason.HTTP_STATUS && e.status() != null
                    && e.status() >= 400 && e.status() < 500
                    && e.status() != 404 && e.status() != 408 && e.status() != 429;
            if (rejected) {
                int n = rejections.incrementAndGet();
                if (n == 1 || n % FAILURE_SUMMARY_EVERY == 0) {
                    log.error("search request rejected ({} in a row): {} (queryDim={}) — check query dim vs collection / filter",
                            n, e.getMessage(), queryDim);
                } else {
                    log.debug("search request rejected ({} in a row): {}", n, e.getMessage());
                }
            } else {
                int n = outages.incrementAndGet();
                if (n == 1 || n % FAILURE_SUMMARY_EVERY == 0) {
                    log.warn("search unavailable ({} in a row): {}", n, e.getMessage());
                } else {
                    log.debug("search unavailable ({} in a row): {}", n, e.getMessage());
                }
            }
        }

        void succeeded() {
            int n = outages.getAndSet(0) + rejections.getAndSet(0);
            if (n > 0) {
                log.info("search recovered after {} failures", n);
            }
        }
    }

    /** 연속 실패 중 요약 로그 간격. */
    static final int FAILURE_SUMMARY_EVERY = 100;

    private final FailureLog failures = new FailureLog();

    /** 의미 문장이 없는 질의(8.4): 필터에 맞는 이벤트를 접어서 최신순. 임계 없음. 인덱서 상태와 무관(Postgres). */
    private List<Item> filterOnly(long ownerId, Set<String> cameras, ParsedQuery parsed) {
        List<Ranked> newest = store.newest(cameras, parsed.from(), parsed.to(), parsed.hoursKst(), RESULT_LIMIT).stream()
                .map(f -> new Ranked(f.eventId(), f.episodeKey(), null, List.of()))
                .toList();
        return present(ownerId, newest);
    }

    /**
     * 서버 측 RRF(2절 8번): 신호마다 순위 r(1부터)에 1/(k + r) 을 더한다. 신호별 원래 cosine 은 임계 판정(8.3, 6-4)에 쓰려고
     * Qdrant 융합 대신 여기서 합친다. 같은 점수면 먼저 나온 신호의 순서를 유지한다.
     */
    static List<Ranked> fuse(List<String> names, List<List<ScoredPoint>> signals) {
        Map<String, double[]> score = new LinkedHashMap<>();
        Map<String, String> episode = new HashMap<>();
        Map<String, List<String>> matched = new HashMap<>();
        for (int s = 0; s < signals.size(); s++) {
            List<ScoredPoint> ranked = signals.get(s);
            for (int r = 0; r < ranked.size(); r++) {
                ScoredPoint p = ranked.get(r);
                score.computeIfAbsent(p.eventId(), k -> new double[1])[0] += 1.0 / (RRF_K + r + 1);
                episode.putIfAbsent(p.eventId(), p.episodeKey());
                matched.computeIfAbsent(p.eventId(), k -> new ArrayList<>()).add(names.get(s));
            }
        }
        List<Ranked> out = new ArrayList<>();
        score.forEach((id, sc) -> out.add(new Ranked(id, episode.get(id), sc[0], List.copyOf(matched.get(id)))));
        out.sort((a, b) -> Double.compare(b.score(), a.score()));   // 안정 정렬 — 동점은 처음 본 순서
        return out;
    }

    /**
     * 같은 episode 는 최고 순위 하나만(5번 결정). 여기서 N 개로 자르지 않는다 — 표시 단계에서 사라진·남의 이벤트가 빠진 뒤에
     * 자른다(먼저 자르면 결과가 N 보다 적거나 noMatch 로 오판).
     */
    static List<Ranked> fold(List<Ranked> ranked) {
        Map<String, Ranked> best = new LinkedHashMap<>();
        for (Ranked r : ranked) {
            best.putIfAbsent(r.episodeKey(), r);
        }
        return List.copyOf(best.values());
    }

    /** 표시 정보는 피드와 같은 경로·모양(EventFeedService) — 순위 순서 유지, 그 사이 사라진 이벤트는 빠진 뒤 상위 N. */
    private List<Item> present(long ownerId, List<Ranked> ranked) {
        Map<String, Ranked> byId = new LinkedHashMap<>();
        ranked.forEach(r -> byId.put(r.eventId(), r));
        return feed.byIds(ownerId, List.copyOf(byId.keySet())).stream()
                .limit(RESULT_LIMIT)
                .map(e -> {
                    Ranked r = byId.get(e.eventId());
                    return new Item(e, r.score(), r.matchedBy(), r.episodeKey());
                })
                .toList();
    }

    /** 융합·접기 중간 결과. */
    record Ranked(String eventId, String episodeKey, Double score, List<String> matchedBy) {
    }
}
