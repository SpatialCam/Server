package com.spatialcam.server.search;

import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import jakarta.annotation.PreDestroy;

import com.spatialcam.server.common.InvalidRequestException;
import com.spatialcam.server.event.EventFeedService;
import com.spatialcam.server.event.EventFeedService.EventResult;
import com.spatialcam.server.metrics.AppMetrics;
import com.spatialcam.server.search.QdrantClient.ScoredPoint;
import com.spatialcam.server.search.QdrantClient.SearchFilter;
import com.spatialcam.server.search.QdrantClient.VectorQuery;

/**
 * 자연어 검색 (REQ-03, rag_design 8.2). 파싱 → 소유 카메라 → (의미 문장이 있으면) 질의 임베딩 + Qdrant → RRF → episode 접기 →
 * 피드와 같은 모양으로 표시 정보. 6-2 범위: text + frame + person 세 신호(같은 필터, 서버 RRF) + 시간 필터 + 카메라 격리 + 접기 +
 * 필터만 질의. 사람 조건·임계는 6-3, 임계 보정은 6-4.
 * <p><b>이미지 신호(6-2)</b>: 질의 텍스트를 CLIP 텍스트 인코더로도 임베딩해 frame·person 벡터와 비교한다. text 질의 임베딩과
 * <b>병렬</b>(서비스는 모델별 lock 이라 두 호출이 겹친다). CLIP 질의만 실패하면 <b>텍스트만으로 계속</b>(사용자 결정 2026-12-01 —
 * 이미지 신호 하나 때문에 검색 전체를 503 으로 막지 않는다), text 질의·Qdrant 가 실패하면 지금처럼 503. 이 원칙을 장애 경로에서도
 * 지킨다(리뷰 S5·S6): CLIP 대기는 요청 시작부터 {@value #CLIP_QUERY_WAIT_MS} ms 까지(남은 시간만), 대기열이 차거나 종료 중이면
 * 기다리지 않고 텍스트만, 세 신호 batch 를 Qdrant 가 4xx 로 거부하면(CLIP 모델 교체로 질의 차원 ≠ 컬렉션 등) 텍스트만으로 1회
 * 다시 묻는다.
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

    /** CLIP 질의 대기열 상한 — 넘치면(동시 질의 폭주) 기다리지 않고 바로 텍스트만으로(요청이 CLIP 때문에 늘어지지 않게). */
    static final int CLIP_QUERY_QUEUE = 32;
    /**
     * CLIP 질의를 기다리는 상한 — <b>요청 시작부터</b>(텍스트 질의에 쓴 시간 포함, 남은 시간만 기다린다). 임베딩 질의 timeout(1.5 s)에
     * 줄 선 시간 여유. 넘으면 텍스트만으로 계속하고, 아직 대기열에 있던 CLIP 작업은 시작할 때 버려진 것을 보고 건너뛴다.
     */
    static final long CLIP_QUERY_WAIT_MS = 2000;
    /** 질의 신호 이름(Qdrant 벡터 이름과 같다) — fuse 의 matchedBy. */
    static final List<String> ALL_SIGNALS = List.of(QdrantClient.TEXT, QdrantClient.FRAME, QdrantClient.PERSON);

    /** 사람 조건으로 거를 이벤트 상한 기본값(6-3 계획 ⑦ — has_id 5,000 UUID ≈ 200 KB [계산], 6-4 측정으로 조정). */
    static final int DEFAULT_PEOPLE_MAX_EVENTS = 5000;

    /**
     * 절제(ablation) 실험의 한 열 — <b>평가 전용</b>(eval-mode 일 때만, 운영은 400; rag_design 13.2 절제 표, 2절 18번과 같은 원칙:
     * 운영 계약에 평가 전용 값을 섞지 않는다). 재기동 없이 한 실행에서 절제 표의 모든 열(text → +frame → +person → +필터 → +τ′)을 잰다.
     * 빠진 값은 운영 동작 그대로.
     *
     * @param signals          쓸 신호 — "text" 는 반드시 포함("frame"·"person" 은 선택). null 이면 셋 다
     * @param filters          false 면 해석한 시간·사람 조건으로 거르지 않고, <b>검색어 전체</b>를 의미 문장으로 임베딩한다(해석기가
     *                         없는 시스템의 기준선 — 조건 표현을 뺀 나머지만 임베딩하면 정보를 잃은 기준선이 된다). 응답의
     *                         interpreted 는 해석 결과 그대로. null 이면 true
     * @param relaxedThreshold false 면 시간·사람 조건이 있어도 완화 임계 τ′ 대신 τ. null 이면 true
     */
    public record Ablation(List<String> signals, Boolean filters, Boolean relaxedThreshold) {

        /** 운영 동작(모든 신호·필터·τ′). */
        public static final Ablation NONE = new Ablation(ALL_SIGNALS, true, true);

        /** 검증한 값 — 신호는 ALL_SIGNALS 순서(text 먼저, fuse·degrade 가 그 순서를 쓴다), null 은 기본값으로. */
        static Ablation validated(Ablation a) {
            if (a == null) {
                return NONE;
            }
            List<String> signals = ALL_SIGNALS;
            if (a.signals() != null) {
                // List.of(...).contains(null) 은 NPE — {"signals":[null]} 도 400 이 되게 null 을 먼저 거른다
                if (a.signals().isEmpty() || !a.signals().stream().allMatch(s -> s != null && ALL_SIGNALS.contains(s))) {
                    throw new InvalidRequestException("ablation.signals must be a non-empty subset of " + ALL_SIGNALS);
                }
                if (!a.signals().contains(QdrantClient.TEXT)) {
                    throw new InvalidRequestException("ablation.signals must include text");
                }
                signals = ALL_SIGNALS.stream().filter(a.signals()::contains).toList();
            }
            return new Ablation(signals, a.filters() == null || a.filters(),
                    a.relaxedThreshold() == null || a.relaxedThreshold());
        }

        boolean uses(String signal) {
            return signals.contains(signal);
        }

        /** 로그용(원문 없음): none 또는 "text+frame,filters=off,relaxed=off". */
        String label() {
            if (equals(NONE)) {
                return "none";
            }
            return String.join("+", signals) + (filters ? "" : ",filters=off") + (relaxedThreshold ? "" : ",relaxed=off");
        }
    }

    /**
     * 요청 한 건의 구간별 소요 — 검색 INFO 로그의 {@code stages=}(6-4 T4 지연 분해, 성능 예산 14절). 이전 구간 끝부터 {@link #lap} 까지를
     * 그 이름에 더한다 → 구간 합 ≈ took. 지나간 구간만 순서대로 남는다(필터만 질의는 list, 의미 질의는 people·gate·embed·clip·qdrant·present).
     * 이름은 고정 문자열이고 질의·이름 같은 원문은 없다(12절).
     * <ul>
     *   <li>names — 소유 카메라·등록 이름 읽기(Postgres), 요청 검증 포함</li>
     *   <li>parse — 질의 해석(규칙 파서)</li>
     *   <li>people — 사람 조건의 이벤트 id 풀기(Postgres)</li>
     *   <li>gate — 질의 임베딩 자리({@link QueryGate})를 기다린 시간(필터 만들기 포함, 자리가 있으면 0 에 가깝다)</li>
     *   <li>embed — text 질의 임베딩(CLIP 질의를 풀에 맡기는 시간 포함)</li>
     *   <li>clip — text 임베딩 뒤 CLIP 질의 벡터를 더 기다린 시간(병렬이라 대개 0 에 가깝다)</li>
     *   <li>qdrant — 신호 batch 질의(이미지 거부 시 text 재질의 포함)</li>
     *   <li>present — RRF·접기·소유 재확인·피드 항목 만들기(Postgres)</li>
     *   <li>list — 필터만 질의의 최신순 목록(Postgres)</li>
     * </ul>
     */
    enum Stage { NAMES, PARSE, PEOPLE, GATE, EMBED, CLIP, QDRANT, PRESENT, LIST }

    static final class Stages {

        private final Map<Stage, Long> nanos = new java.util.EnumMap<>(Stage.class);
        private long mark;

        Stages(long started) {
            this.mark = started;
        }

        /** 지난 구간 끝부터 지금까지를 stage 에 더한다. */
        void lap(Stage stage) {
            long now = System.nanoTime();
            nanos.merge(stage, now - mark, Long::sum);
            mark = now;
        }

        /** 구간별 합(ns) — 지표용. 지난 구간만. */
        void forEach(java.util.function.BiConsumer<Stage, Long> action) {
            nanos.forEach(action);
        }

        /** "names:1.2,parse:0.1,embed:120.4" — ms, 소수 첫째 자리. 지난 구간이 없으면 "none". */
        @Override
        public String toString() {
            if (nanos.isEmpty()) {
                return "none";
            }
            StringBuilder b = new StringBuilder();
            nanos.forEach((stage, ns) -> b.append(b.isEmpty() ? "" : ",")
                    .append(stage.name().toLowerCase(java.util.Locale.ROOT)).append(':')
                    .append(String.format(java.util.Locale.ROOT, "%.1f", ns / 1_000_000.0)));
            return b.toString();
        }
    }

    static final String DISABLED_DETAIL = "search is disabled";
    static final String UNAVAILABLE_DETAIL = "search is temporarily unavailable";

    /**
     * 검색 응답.
     *
     * @param noMatch 보여 줄 결과가 없다 — 화면이 "관련 영상을 찾을 수 없습니다" 를 띄운다(에러 아님)
     * @param source     질의를 해석한 구현(서버 로그·평가용 — REST 응답에는 싣지 않는다)
     * @param topCosines 평가용(응답에는 eval-mode 일 때만 실린다): 임계 판정 <b>전</b> 1위 결과의 신호별 원래 cosine — 실제로 물은
     *                   신호 중 그 결과가 나온 것만. 임계 τ/τ′ 를 dev 세트로 오프라인 보정하는 입력(6-4 T2). 의미 검색을 했는데 후보가
     *                   없으면 빈 맵, 의미 검색을 하지 않은 질의(필터만·카메라 없음·조건 없음)는 null(임계가 적용되지 않음)
     * @param signals    평가용(topCosines 와 같이): 실제로 Qdrant 에 물은 신호(text 먼저). CLIP 질의가 실패하거나 늦으면 text 만 —
     *                   보정 스크립트가 이것으로 degrade 된 질의를 입력에서 걸러낸다. 사람 조건에 맞는 이벤트가 없어 묻지 않았으면
     *                   빈 목록, 의미 검색을 하지 않은 질의는 null
     */
    public record Result(ParsedQuery parsed, boolean noMatch, List<Item> items, Interpretation.Source source,
                         Map<String, Double> topCosines, List<String> signals) {
    }

    /** 의미 검색 결과 + 임계 판정 전 1위의 신호별 cosine(후보가 없으면 빈 맵) + 실제로 물은 신호. */
    private record Semantic(List<Item> items, Map<String, Double> topCosines, List<String> signals) {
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

    /** 질의 해석 전략(규칙 / 나중의 LLM) — 서비스는 역할에만 의존한다. */
    private final QueryInterpreter interpreter;
    /** 기준 시각을 주지 않은 요청의 "지금" — 해석기들이 같은 기준을 쓰도록 여기서 정해 넘긴다. */
    private final Clock clock;
    private final SearchStore store;
    private final EventFeedService feed;
    private final RagProperties properties;
    private final ObjectProvider<EmbeddingClient> embedding;
    private final ObjectProvider<QdrantClient> qdrant;
    /** 관찰용(로그)만 — 검색을 막는 데 쓰지 않는다. */
    private final ObjectProvider<RagStatus> status;
    /**
     * CLIP 질의 스레드 — 수는 {@code spatialcam.rag.query.concurrency}(질의 임베딩 자리 수와 같다: 자리를 잡은 검색만 CLIP 을 맡기므로
     * 스레드가 더 많아도 놀고, 적으면 자리를 잡은 검색이 CLIP 을 줄 서서 기다린다). 대기열 {@value #CLIP_QUERY_QUEUE}(자리를 놓은 뒤에도
     * 아직 끝나지 않은 CLIP 작업 몫). rag 가 꺼져 있으면 만들지 않는다(null).
     */
    private final ThreadPoolExecutor clipQueries;
    /** 검색 지표(전체 시간·구간·해석기). Spring 밖(단위 테스트)에서는 기록하지 않는다. */
    private AppMetrics metrics = AppMetrics.NOOP;
    /** 정답 없음 임계 τ/τ′(6-3 B). 기본은 모두 통과. */
    private SearchThresholds thresholds = SearchThresholds.NONE;
    /** 사람 조건 이벤트 상한(spatialcam.rag.people-max-events). 넘으면 최신 것만 — WARN(개수만). 위치 조건 후보에도 같은 상한. */
    private int peopleMaxEvents = DEFAULT_PEOPLE_MAX_EVENTS;
    /**
     * 체류 카드 접기 스위치(spatialcam.feed.fold-stays, 피드와 같은 값). 켜져 있으면 검색 결과의 체류 대표도 피드처럼 ENDED(있으면) —
     * stayStart·arrivedVia 를 피드와 같이 싣는다. 끄면 이 기능 이전 동작(순위가 가장 높은 이벤트 + 최신 단계·머문 시간).
     */
    private boolean foldStays = true;
    /** 질의 임베딩 동시 상한(텍스트·CLIP 질의를 한 자리로) — 넘치면 503 BUSY. 인덱싱 경로는 지나지 않는다. */
    private final QueryGate gate;
    /** CLIP 질의의 연속 실패 수 — 첫 번째만 WARN, 회복 시 INFO 1회(degrade 는 응답에 드러나지 않으므로 로그로 남긴다). */
    private final AtomicInteger clipFailures = new AtomicInteger();

    /** Spring 이 쓰는 생성자 — 생성자가 둘이라 명시한다. */
    @Autowired
    public SearchService(QueryInterpreter interpreter, SearchStore store, EventFeedService feed, RagProperties properties,
                         ObjectProvider<EmbeddingClient> embedding, ObjectProvider<QdrantClient> qdrant,
                         ObjectProvider<RagStatus> status) {
        this.interpreter = interpreter;
        this.clock = Clock.systemUTC();
        this.store = store;
        this.feed = feed;
        this.properties = properties;
        this.embedding = embedding;
        this.qdrant = qdrant;
        this.status = status;
        this.clipQueries = properties.enabled() ? clipPool(properties.query().concurrency(), CLIP_QUERY_QUEUE) : null;
        this.gate = new QueryGate(properties.query().concurrency(), properties.query().maxWait());
    }

    /** 테스트용 — CLIP 질의 풀을 바꿔 끼운다(대기열 가득·종료 중 분기). */
    SearchService(QueryInterpreter interpreter, SearchStore store, EventFeedService feed, RagProperties properties,
                  ObjectProvider<EmbeddingClient> embedding, ObjectProvider<QdrantClient> qdrant,
                  ObjectProvider<RagStatus> status, ThreadPoolExecutor clipQueries) {
        this.interpreter = interpreter;
        this.clock = Clock.systemUTC();
        this.store = store;
        this.feed = feed;
        this.properties = properties;
        this.embedding = embedding;
        this.qdrant = qdrant;
        this.status = status;
        this.clipQueries = clipQueries;
        this.gate = new QueryGate(properties.query().concurrency(), properties.query().maxWait());
    }

    /** 고정 threads 개 + 대기열 queue(넘치면 RejectedExecutionException → 텍스트만). */
    static ThreadPoolExecutor clipPool(int threads, int queue) {
        return new ThreadPoolExecutor(threads, threads, 0, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(queue), r -> {
            Thread t = new Thread(r, "search-clip-query");
            t.setDaemon(true);
            return t;
        }, new ThreadPoolExecutor.AbortPolicy());
    }

    @org.springframework.beans.factory.annotation.Value("${spatialcam.rag.people-max-events:" + DEFAULT_PEOPLE_MAX_EVENTS + "}")
    void peopleMaxEvents(int max) {
        if (max < 1) {
            throw new IllegalArgumentException("spatialcam.rag.people-max-events must be >= 1, got " + max);
        }
        this.peopleMaxEvents = max;
    }

    @org.springframework.beans.factory.annotation.Value("${spatialcam.feed.fold-stays:true}")
    void foldStays(boolean foldStays) {
        this.foldStays = foldStays;
    }

    @Autowired(required = false)
    void metrics(AppMetrics metrics) {
        this.metrics = metrics == null ? AppMetrics.NOOP : metrics;
    }

    @Autowired(required = false)
    void thresholds(SearchThresholds thresholds) {
        this.thresholds = thresholds == null ? SearchThresholds.NONE : thresholds;
        this.thresholds.oddities().forEach(w -> log.warn("search config: {}", w));   // 거부하지 않는다 — 6-4 조정 중일 수 있다
    }

    @PreDestroy
    void shutdown() {
        if (clipQueries != null) {
            clipQueries.shutdownNow();
        }
    }

    /** 평가 모드인가(spatialcam.rag.eval-mode) — 응답에 평가 전용 정보(debug)를 실을지. */
    public boolean evalMode() {
        return properties.evalMode();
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
        return search(ownerId, query, referenceTime, null);
    }

    /**
     * 절제 실험을 고를 수 있는 검색 — {@code ablation} 은 평가 전용({@link Ablation}).
     *
     * @throws InvalidRequestException 위와 같고, 운영(eval-mode=false)에서 ablation 이 오거나 값이 틀리면 (→ 400)
     */
    public Result search(long ownerId, String query, String referenceTime, Ablation ablation) {
        long started = System.nanoTime();
        AppMetrics.SearchOutcome outcome = AppMetrics.SearchOutcome.ERROR;
        try {
            Result result = run(ownerId, query, referenceTime, ablation, started);
            outcome = result.noMatch() ? AppMetrics.SearchOutcome.NO_MATCH : AppMetrics.SearchOutcome.RESULTS;
            return result;
        } catch (InvalidRequestException e) {
            outcome = AppMetrics.SearchOutcome.INVALID;
            throw e;
        } catch (SearchUnavailableException e) {
            outcome = switch (e.kind()) {
                case DISABLED -> AppMetrics.SearchOutcome.DISABLED;
                case UNAVAILABLE -> AppMetrics.SearchOutcome.UNAVAILABLE;
                case BUSY -> AppMetrics.SearchOutcome.BUSY;
            };
            throw e;
        } finally {
            metrics.search(outcome, System.nanoTime() - started);
        }
    }

    private Result run(long ownerId, String query, String referenceTime, Ablation ablation, long started) {
        Stages stages = new Stages(started);
        String q = validQuery(query);
        Instant reference = reference(referenceTime);
        Ablation options = ablation(ablation);
        if (!properties.enabled()) {
            throw new SearchUnavailableException(SearchUnavailableException.Kind.DISABLED, DISABLED_DETAIL);
        }

        Set<String> cameras = store.ownedCameras(ownerId);
        // 등록 이름(내 카메라 프로필, 삭제 제외)은 요청마다 — 이름 변경·삭제가 바로 반영된다. 카메라가 없으면 읽지 않는다
        Map<String, Set<String>> names = cameras.isEmpty() ? Map.of() : store.profileNames(ownerId);
        // 비교 키가 같은 이름("Jisu"/"jisu", "엄마"/"엄마 ", NFC/NFD)은 한 사람 조건으로 묶는다 — 따로 넘기면 파서에서 먼저 잡힌 쪽만
        // 남고 다른 쪽 프로필이 조용히 빠진다(검토 S-1). 대표 표기는 저장소 순서의 첫 이름
        Map<String, Set<String>> byKey = new LinkedHashMap<>();
        Map<String, String> display = new LinkedHashMap<>();
        names.forEach((name, ids) -> {
            String key = com.spatialcam.server.common.TextNormalizer.nameKey(name);
            if (!key.isEmpty()) {
                display.putIfAbsent(key, name);
                byKey.computeIfAbsent(key, k -> new java.util.LinkedHashSet<>()).addAll(ids);
            }
        });
        stages.lap(Stage.NAMES);
        // 카메라가 없으면 외부 해석기를 부르지 않는다 — 결과가 없을 질의를 밖으로 보낼 이유가 없다(검토 S-5)
        Interpretation interpretation = interpreter.interpret(new QueryContext(q,
                reference == null ? clock.instant() : reference, List.copyOf(display.values()), ownerId,
                !cameras.isEmpty()));
        ParsedQuery parsed = searchable(registeredSpelling(interpretation.parsed(), display));
        stages.lap(Stage.PARSE);
        metrics.interpreter(interpretation.source(), interpretation.fallbackReason());
        // 절제 "필터 끔": 조건 없이 검색어 전체를 의미 문장으로(해석 결과는 응답의 interpreted 로만 나간다)
        ParsedQuery effective = options.filters() ? parsed : new ParsedQuery(null, null, null, q, List.of());
        Set<String> people = new java.util.LinkedHashSet<>();
        List<Set<String>> perPerson = new ArrayList<>();
        effective.people().forEach(n -> {                        // 여러 이름 = 기본 OR (미결 9)
            Set<String> ids = byKey.getOrDefault(com.spatialcam.server.common.TextNormalizer.nameKey(n), Set.of());
            people.addAll(ids);
            perPerson.add(Set.copyOf(ids));
        });
        // "함께"(ALL, 사용자 결정 12-04): 사람마다 묶음 — 한 이벤트에 모든 묶음이 있어야 한다. null = OR
        List<Set<String>> everyone = effective.requiresEveryone() ? List.copyOf(perPerson) : null;
        List<Item> items;
        Map<String, Double> topCosines = null;
        List<String> queried = null;
        if (cameras.isEmpty() || (effective.filterOnly() && !effective.hasTimeCondition() && !effective.hasPeople()
                && !effective.hasEventConditions())) {
            items = List.of();   // 카메라가 없으면 Qdrant 를 부르지 않는다 / 아무 조건도 없는 질의는 결과 없음
        } else if (effective.filterOnly() || onlyUnindexedTypes(effective)) {
            // 의미 문장이 없거나, 고른 종류가 모두 색인되지 않는 것(UNKNOWN_DETECTED)이면 Postgres 최신순 — 벡터가 없어 순위를 매길 수 없다
            items = filterOnly(ownerId, cameras, effective, people, everyone);
            stages.lap(Stage.LIST);
        } else {
            Semantic semantic = semantic(ownerId, cameras, effective, people, everyone, started, options, stages);
            items = semantic.items();
            topCosines = semantic.topCosines();
            queried = semantic.signals();
        }

        RagStatus indexer = status.getIfAvailable();   // 관찰용 — 검색을 막지 않는다
        log.info("search: length={} interpreter={} dateRange={} hours={} people={} types={} subjects={} places={} semantic={} cameras={} results={} indexer={} ablation={} stages={} took={}ms",
                q.codePointCount(0, q.length()), interpretation.label(), parsed.hasDateRange(), parsed.hoursKst() != null,
                parsed.people().size(), parsed.types(), parsed.subjects(), parsed.places().size(),
                !effective.filterOnly() && !onlyUnindexedTypes(effective), cameras.size(), items.size(),
                indexer == null ? "none" : indexer.state(), options.label(), stages,
                (System.nanoTime() - started) / 1_000_000);
        stages.forEach(metrics::searchStage);
        return new Result(parsed, items.isEmpty(), items, interpretation.source(), topCosines, queried);
    }

    /**
     * 해석된 이름을 등록 표기로(검토 N-7): 응답 interpreted.people 이 질의에 쓴 표기(대소문자·NFD·공백)가 아니라 화면의 이름과 같게.
     * 해석기는 등록 목록 안의 이름만 낸다(V-검증) — 목록에 없으면 그대로 둔다.
     */
    static ParsedQuery registeredSpelling(ParsedQuery p, Map<String, String> display) {
        List<String> people = p.people().stream()
                .map(n -> display.getOrDefault(com.spatialcam.server.common.TextNormalizer.nameKey(n), n))
                .distinct()
                .toList();
        return people.equals(p.people()) ? p : p.withPeople(people);
    }

    /**
     * 해석을 실제로 검색할 수 있는 조건으로(검토 N5) — 응답 interpreted 와 검색 조건이 같아야 사용자가 "이렇게 이해했어요" 를 믿을 수 있다.
     * UNKNOWN_DETECTED 는 의미 검색에 색인되지 않는다(rag_design 4절):
     * <ul>
     *   <li>종류가 UNKNOWN_DETECTED 뿐인데 의미 문장이 있으면 → 필터만 질의(감지 카드 최신순)이고 문장은 쓰이지 않으므로 문장을 비운다.
     *       종류를 버리고 문장으로 의미 검색하지 않는 이유: 해석기가 고른 구조화 조건이 우선이고, 감지 카드는 문장으로 순위를 매길 수 없다.</li>
     *   <li>색인되는 종류와 함께(선택 표현이 있어 둘 다 남은 경우)인데 의미 문장이 있으면 → 의미 검색에선 UNKNOWN_DETECTED 를 찾을 수
     *       없으므로 그 종류를 뺀다. 의미 문장이 없으면(필터만) Postgres 가 둘 다 찾으므로 그대로.</li>
     * </ul>
     * 계약 필드는 그대로(types·text 의 뜻 = 실제로 건 조건).
     */
    static ParsedQuery searchable(ParsedQuery p) {
        if (p.filterOnly() || p.types().isEmpty()) {
            return p;
        }
        if (onlyUnindexedTypes(p)) {
            return p.withText("");
        }
        List<String> indexed = kinds(p).stream().filter(SearchVocabulary.EventKind::indexed).map(Enum::name).toList();
        return indexed.size() == p.types().size() ? p : p.withConditions(indexed, p.subjects(), p.places());
    }

    /** 종류 조건이 있고 그 종류가 모두 의미 검색에 색인되지 않는다(UNKNOWN_DETECTED 만) — Qdrant 에는 점이 없다. */
    static boolean onlyUnindexedTypes(ParsedQuery p) {
        List<SearchVocabulary.EventKind> kinds = kinds(p);
        return !kinds.isEmpty() && kinds.stream().noneMatch(SearchVocabulary.EventKind::indexed);
    }

    private static List<SearchVocabulary.EventKind> kinds(ParsedQuery p) {
        return p.types().stream().map(SearchVocabulary.EventKind::of).flatMap(java.util.Optional::stream).toList();
    }

    /** 검증된 종류·주체·위치 → 저장소·Qdrant 숫자. 어휘 밖 값은 건너뛴다(검증기를 거치지 않은 해석기의 방어선). */
    static SearchStore.Conditions conditions(ParsedQuery p) {
        Set<Integer> types = new java.util.TreeSet<>();
        kinds(p).forEach(k -> types.add(k.code()));
        Set<Integer> classIds = new java.util.TreeSet<>();
        p.subjects().stream().map(SearchVocabulary.Subject::of).flatMap(java.util.Optional::stream)
                .forEach(x -> classIds.add(x.classId()));
        List<ParsedQuery.Place> places = p.places().stream()
                .filter(pl -> SearchVocabulary.furniture(pl.classId()).isPresent()
                        && (pl.relation() == null || SearchVocabulary.Relation.of(pl.relation()).isPresent()))
                .toList();
        return new SearchStore.Conditions(types, classIds, places);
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

    /** ablation: 평가 모드에서만(referenceTime 과 같은 원칙). 없으면 운영 동작. */
    private Ablation ablation(Ablation ablation) {
        if (ablation == null) {
            return Ablation.NONE;
        }
        if (!properties.evalMode()) {
            throw new InvalidRequestException("ablation is accepted only in evaluation mode");
        }
        return Ablation.validated(ablation);
    }

    /**
     * 의미 문장이 있는 질의: text 질의 벡터 ∥ CLIP 질의 벡터 → Qdrant batch 1회(text·frame·person, 같은 필터) → RRF → 접기 →
     * 소유 재확인 → 상위 N. CLIP 질의가 실패·지연되거나 세 신호 batch 가 거부되면 text 신호만으로.
     *
     * 사람 조건이 있으면 먼저 Postgres 에서 그 사람의 이벤트 id 를 풀어 세 신호 모두의 has_id 로 건다 — 0건이면 임베딩·Qdrant 를
     * 부르지 않고 결과 없음(사람이 확실히 없는 질의).
     *
     * @param people  사람 조건의 프로필 id 들(OR), 없으면 빈 집합
     * @param everyone "함께"(ALL)면 사람마다 프로필 id 묶음, 아니면 null
     * @param started 요청 시작(nanoTime) — CLIP 대기 deadline 의 기준
     * @param options 절제 실험(평가 전용) — 운영은 {@link Ablation#NONE}. 이미지 신호를 하나도 안 쓰면 CLIP 질의를 시작하지 않는다
     * @param stages  구간별 소요(로그용)
     */
    private Semantic semantic(long ownerId, Set<String> cameras, ParsedQuery parsed, Set<String> people,
                                List<Set<String>> everyone, long started, Ablation options, Stages stages) {
        Set<String> eventIds = null;
        if (!people.isEmpty()) {
            List<String> ids = everyone != null
                    ? store.eventsWithEveryone(cameras, everyone, parsed.from(), parsed.to(), peopleMaxEvents + 1)
                    : store.eventsWithPeople(cameras, people, parsed.from(), parsed.to(), peopleMaxEvents + 1);
            stages.lap(Stage.PEOPLE);
            if (ids.isEmpty()) {
                return new Semantic(List.of(), Map.of(), List.of());
            }
            if (ids.size() > peopleMaxEvents) {
                log.warn("search: people condition matched more than {} events, searching the newest {} only",
                        peopleMaxEvents, peopleMaxEvents);
                ids = ids.subList(0, peopleMaxEvents);
            }
            eventIds = Set.copyOf(ids);
        }
        SearchStore.Conditions conditions = conditions(parsed);
        if (!conditions.places().isEmpty()) {
            // 위치는 Qdrant payload 에 없다(재색인 없이) — Postgres 에서 내 카메라·기간의 후보 id 를 풀어 사람 조건과 교집합
            List<String> ids = store.eventsAtPlaces(cameras, conditions.places(), parsed.from(), parsed.to(),
                    peopleMaxEvents + 1);
            stages.lap(Stage.PEOPLE);
            if (ids.size() > peopleMaxEvents) {
                log.warn("search: place condition matched more than {} events, searching the newest {} only",
                        peopleMaxEvents, peopleMaxEvents);
                ids = ids.subList(0, peopleMaxEvents);
            }
            Set<String> atPlaces = new java.util.LinkedHashSet<>(ids);
            if (eventIds != null) {
                atPlaces.retainAll(eventIds);
            }
            if (atPlaces.isEmpty()) {
                return new Semantic(List.of(), Map.of(), List.of());
            }
            eventIds = Set.copyOf(atPlaces);
        }
        SearchFilter filter = new SearchFilter(cameras,
                parsed.from() == null ? null : parsed.from().toEpochMilli(),
                parsed.to() == null ? null : parsed.to().toEpochMilli(),
                parsed.hoursKst(), eventIds, conditions.types(), conditions.classIds());
        EmbeddingClient embedder = embedding.getObject();
        long deadline = started + TimeUnit.MILLISECONDS.toNanos(CLIP_QUERY_WAIT_MS);
        boolean images = options.uses(QdrantClient.FRAME) || options.uses(QdrantClient.PERSON);
        CompletableFuture<float[]> clip = null;
        List<VectorQuery> queries = new ArrayList<>();
        List<List<ScoredPoint>> signals;
        Integer queryDim = null;
        try {
            ClipVector clipVector;
            // 질의 임베딩(텍스트 + CLIP) 동안만 자리를 잡는다 — 자리가 없으면 여기서 503 BUSY(임베딩 서비스에 닿기 전).
            // Qdrant 는 병목이 아니므로 자리를 놓은 뒤에 묻는다. 예외가 나도 try-with-resources 가 반납한다
            try (QueryGate.Permit permit = gate.enter()) {
                stages.lap(Stage.GATE);
                clip = images ? startClip(embedder, parsed.text(), deadline) : null;
                float[] vector = embedder.embedQuery(parsed.text());   // 질의 경로 timeout(1.5 s)
                stages.lap(Stage.EMBED);
                queryDim = vector.length;
                queries.add(new VectorQuery(QdrantClient.TEXT, vector, filter, CANDIDATES));
                clipVector = clip == null ? null : awaitClip(clip, deadline);
                if (clip != null) {
                    stages.lap(Stage.CLIP);
                }
            }
            if (clipVector != null && clipVector.vector() == null) {
                clipFailed(clipVector.failure());
            } else if (clipVector != null) {
                for (String imageSignal : List.of(QdrantClient.FRAME, QdrantClient.PERSON)) {
                    if (options.uses(imageSignal)) {
                        queries.add(new VectorQuery(imageSignal, clipVector.vector(), filter, CANDIDATES));
                    }
                }
            }
            signals = query(queries);
            stages.lap(Stage.QDRANT);
        } catch (RagDependencyException e) {
            if (clip != null) {
                clip.cancel(true);
            }
            failures.failed(e, queryDim);
            throw new SearchUnavailableException(SearchUnavailableException.Kind.UNAVAILABLE, UNAVAILABLE_DETAIL);
        }
        failures.succeeded();
        // 실제로 물은 신호(text 먼저 — 이미지가 빠지거나 거부되면 text 만). queries 와 같은 순서
        List<String> names = queries.subList(0, signals.size()).stream().map(VectorQuery::using).toList();
        List<Ranked> ranked = arrivals(cameras, fold(fuse(names, signals)));
        Map<String, String> ends = stayEnds(cameras, ranked);
        List<Ranked> shown = withStayEnds(ranked, ends);
        // 카드가 ENDED 로 바뀌었어도 임계 판정은 Qdrant 가 맞힌 이벤트의 cosine 으로(ENDED 는 그 신호에 없을 수 있다)
        Map<String, String> matched = new HashMap<>();
        for (int i = 0; i < shown.size(); i++) {
            matched.putIfAbsent(shown.get(i).eventId(), ranked.get(i).eventId());
        }
        // ENDED 카드는 그 이벤트의 단계·머문 시간 그대로(피드 카드와 같은 이벤트에서, 검토 N1) — 최신 값 맞추기는 ENDED 가 없는 체류만
        List<Item> items = latestStay(cameras, present(ownerId, shown), Set.copyOf(ends.values()));
        stages.lap(Stage.PRESENT);
        boolean relaxed = options.relaxedThreshold() && SearchThresholds.relaxed(parsed);
        SearchThresholds.Signals threshold = relaxed ? thresholds.forQuery(parsed) : thresholds.strict();
        Map<String, Double> top = items.isEmpty() ? Map.of()
                : cosines(names, signals, matched.getOrDefault(items.get(0).event().eventId(), items.get(0).event().eventId()));
        if (!items.isEmpty() && !threshold.passes(top)) {
            log.info("search: top result below the threshold, answering no match (relaxed={})", relaxed);
            return new Semantic(List.of(), top, names);
        }
        return new Semantic(items, top, names);
    }

    /** 한 이벤트의 신호별 원래 cosine(그 신호에 나온 경우만). */
    static Map<String, Double> cosines(List<String> names, List<List<ScoredPoint>> signals, String eventId) {
        Map<String, Double> out = new LinkedHashMap<>();
        for (int s = 0; s < signals.size(); s++) {
            for (ScoredPoint p : signals.get(s)) {
                if (p.eventId().equals(eventId)) {
                    out.put(names.get(s), p.score());
                    break;
                }
            }
        }
        return out;
    }

    /**
     * Qdrant batch. 이미지 신호가 들어간 batch 를 Qdrant 가 <b>요청 거부</b>(4xx — CLIP 모델 교체로 질의 차원 ≠ 컬렉션 등)로 돌려주면
     * text 단독으로 한 번 더 묻는다(리뷰 S5) — 이미지 신호 때문에 검색 전체를 503 으로 막지 않는다. 텍스트만으로도 실패하면 그 예외.
     * 반환 목록의 크기 = 실제로 물은 신호 수(1 또는 3).
     */
    private List<List<ScoredPoint>> query(List<VectorQuery> queries) {
        QdrantClient client = qdrant.getObject();
        if (queries.size() == 1) {
            return client.queryBatch(queries);
        }
        List<List<ScoredPoint>> signals;
        try {
            signals = client.queryBatch(queries);
        } catch (RagDependencyException e) {
            if (!isRejection(e)) {
                throw e;
            }
            clipFailed("image signals rejected by " + e.getMessage());
            return client.queryBatch(queries.subList(0, 1));
        }
        clipSucceeded();
        return signals;
    }

    /** 요청 거부(4xx) — 장애(timeout·5xx)·인증·없음(401·403·404·408·429)은 제외: 그건 텍스트만으로 물어도 같다. */
    private static boolean isRejection(RagDependencyException e) {
        if (e.reason() != RagDependencyException.Reason.HTTP_STATUS || e.status() == null) {
            return false;
        }
        int s = e.status();
        return s >= 400 && s < 500 && s != 401 && s != 403 && s != 404 && s != 408 && s != 429;
    }

    /**
     * CLIP 질의를 스레드 풀에 맡긴다. 대기열이 차 있거나 종료 중이면(RejectedExecutionException) 바로 실패한 future — 기다리지 않고
     * 텍스트만. 대기열에서 꺼냈을 때 이미 버려졌거나(요청이 텍스트만으로 끝남 → cancel) deadline 이 지났으면 임베딩 서비스에 보내지
     * 않는다(버려진 질의가 서비스 lock 을 잡아 다음 질의를 늦추지 않게).
     */
    private CompletableFuture<float[]> startClip(EmbeddingClient embedder, String text, long deadline) {
        CompletableFuture<float[]> f = new CompletableFuture<>();
        if (clipQueries == null) {
            f.completeExceptionally(new RejectedExecutionException("clip query pool is off"));
            return f;
        }
        try {
            clipQueries.execute(() -> {
                if (f.isDone() || System.nanoTime() - deadline >= 0) {
                    f.cancel(false);
                    return;
                }
                try {
                    f.complete(embedder.embedClipQuery(text));
                } catch (RuntimeException e) {
                    f.completeExceptionally(e);
                }
            });
        } catch (RejectedExecutionException e) {
            f.completeExceptionally(e);
        }
        return f;
    }

    /** CLIP 질의 결과 — vector 가 null 이면 failure 가 사유(원문 없음). */
    private record ClipVector(float[] vector, String failure) {
    }

    /** CLIP 질의 벡터를 deadline 까지(남은 시간만) 기다린다. 실패·지연이면 사유와 함께 null(텍스트만으로 계속). */
    private ClipVector awaitClip(CompletableFuture<float[]> clip, long deadline) {
        try {
            return new ClipVector(clip.get(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS), null);
        } catch (ExecutionException e) {
            return new ClipVector(null, e.getCause() instanceof RagDependencyException r ? r.getMessage()
                    : e.getCause() == null ? "unknown" : e.getCause().getClass().getSimpleName());
        } catch (java.util.concurrent.CancellationException e) {
            return new ClipVector(null, "clip query abandoned");
        } catch (TimeoutException e) {
            clip.cancel(true);
            return new ClipVector(null, "clip query did not finish within " + CLIP_QUERY_WAIT_MS + " ms of the request");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            clip.cancel(true);
            return new ClipVector(null, "interrupted");
        }
    }

    /** 이미지 신호 없이 검색한 요청 — 연속의 첫 번째(와 {@value #FAILURE_SUMMARY_EVERY}번째마다)만 WARN. */
    private void clipFailed(String reason) {
        int n = clipFailures.incrementAndGet();
        if (n == 1 || n % FAILURE_SUMMARY_EVERY == 0) {
            log.warn("image search signals unavailable ({} in a row), searching with text only: {}", n, reason);
        } else {
            log.debug("image search signals unavailable ({} in a row): {}", n, reason);
        }
    }

    /** 이미지 신호를 포함해 검색한 요청 — 연속 실패 뒤면 INFO 1회. */
    private void clipSucceeded() {
        int n = clipFailures.getAndSet(0);
        if (n > 0) {
            log.info("image search signals recovered after {} text-only searches", n);
        }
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
    /** 필터만 질의 — 사람 조건이 있으면 같은 문장에서 그 사람의 이벤트만(Postgres, 상한 없음 — 최신 N 건만 읽는다). */
    private List<Item> filterOnly(long ownerId, Set<String> cameras, ParsedQuery parsed, Set<String> people,
                                  List<Set<String>> everyone) {
        SearchStore.Conditions conditions = conditions(parsed);
        List<SearchStore.Folded> found;
        if (!conditions.none()) {   // 종류·주체·위치 조건(검색 조건 필터 12-08) — 같은 접기·최신순 문장에 더 건다
            found = store.newest(cameras, parsed.from(), parsed.to(), parsed.hoursKst(),
                    everyone == null && !people.isEmpty() ? people : null, everyone, conditions, RESULT_LIMIT);
        } else {
            found = everyone != null
                    ? store.newestWithEveryone(cameras, parsed.from(), parsed.to(), parsed.hoursKst(), everyone, RESULT_LIMIT)
                    : store.newest(cameras, parsed.from(), parsed.to(), parsed.hoursKst(),
                            people.isEmpty() ? null : people, RESULT_LIMIT);
        }
        List<Ranked> newest = found.stream()
                .map(f -> new Ranked(f.eventId(), f.episodeKey(), null, List.of()))
                .toList();
        List<Ranked> folded = arrivals(cameras, newest);
        return present(ownerId, withStayEnds(folded, stayEnds(cameras, folded)));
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

    /** 같은 도착 접기(12-04, 피드와 같은 규칙): 저장소에서 접기 관계를 읽어 {@link #foldArrivals} 로. */
    private List<Ranked> arrivals(Set<String> cameras, List<Ranked> ranked) {
        if (ranked.size() < 2) {
            return ranked;
        }
        return foldArrivals(ranked, store.arrivalEpisodes(cameras, ranked.stream().map(Ranked::eventId).toList()));
    }

    /**
     * 체류 대표를 피드와 같게(검색 조건 필터 12-08, 스위치 {@link #foldStays}): 대표가 체류 이벤트(STARTED, 또는 필터만 질의의 최신
     * ENDED)이고 같은 체류의 ENDED 가 있으면 카드를 <b>가장 이른 ENDED</b>(피드에서 STARTED 가 접히는 카드, stayEnd)로 바꾼다 — 표시
     * 단계(피드와 같은 문장)가 그 ENDED 의 stayStart·arrivedVia 를 피드와 똑같이 싣는다. 자리·점수·matchedBy·접기 키는 그대로(검색이
     * 맞힌 것은 그 체류다). 스위치가 꺼져 있으면 아무것도 바꾸지 않는다(이전 동작).
     *
     * @return 대표 id → 카드로 쓸 ENDED id(바꿀 것이 없으면 빈 맵). ENDED 가 이미 가장 이른 ENDED 면 자기 자신
     */
    private Map<String, String> stayEnds(Set<String> cameras, List<Ranked> ranked) {
        if (!foldStays || ranked.isEmpty()) {
            return Map.of();
        }
        List<String> candidates = ranked.stream().filter(r -> r.episodeKey() != null && !r.episodeKey().equals(r.eventId()))
                .map(Ranked::eventId).toList();   // 체류(episode 키가 자기 id 가 아닌 것)만 묻는다
        if (candidates.isEmpty()) {
            return Map.of();
        }
        return store.stayEnds(cameras, candidates);
    }

    private static List<Ranked> withStayEnds(List<Ranked> ranked, Map<String, String> ends) {
        if (ends.isEmpty()) {
            return ranked;
        }
        return ranked.stream().map(r -> {
            String end = ends.get(r.eventId());
            return end == null ? r : new Ranked(end, r.episodeKey(), r.score(), r.matchedBy());
        }).toList();
    }

    /**
     * 접힌 이동 멈춤(SETTLED)과 그것을 접은 체류(STARTED 의 episode)가 <b>둘 다</b> 결과에 있으면 체류 카드 하나로: 자리는 둘 중
     * 앞선 쪽, 점수는 큰 쪽, matchedBy 는 합친다. 체류가 결과에 없으면 SETTLED 를 그대로 둔다 — 검색이 맞힌 것은 그 이동이다.
     *
     * @param into 접힌 SETTLED id → 접은 체류의 episode 키
     */
    static List<Ranked> foldArrivals(List<Ranked> ranked, Map<String, String> into) {
        if (into.isEmpty()) {
            return ranked;
        }
        Map<String, Ranked> byEpisode = new HashMap<>();
        ranked.forEach(r -> byEpisode.putIfAbsent(r.episodeKey(), r));
        Map<String, Ranked> out = new LinkedHashMap<>();   // 접기 키 → 카드(처음 나온 자리)
        Map<String, Double> score = new HashMap<>();
        Map<String, java.util.LinkedHashSet<String>> matched = new HashMap<>();
        for (Ranked r : ranked) {
            String target = into.get(r.eventId());
            String key = target != null && !target.equals(r.episodeKey()) && byEpisode.containsKey(target)
                    ? target : r.episodeKey();
            out.putIfAbsent(key, byEpisode.get(key) != null && key.equals(target) ? byEpisode.get(key) : r);
            if (r.score() != null) {
                score.merge(key, r.score(), Math::max);
            }
            matched.computeIfAbsent(key, k -> new java.util.LinkedHashSet<>()).addAll(r.matchedBy());
        }
        List<Ranked> folded = new ArrayList<>();
        out.forEach((key, card) -> folded.add(new Ranked(card.eventId(), card.episodeKey(), score.get(key),
                List.copyOf(matched.get(key)))));
        return folded;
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

    /**
     * 의미 질의의 체류 대표는 순위가 가장 높은 이벤트라 STARTED 일 수 있다 — 그 사이 체류가 끝났으면 카드가 "머무는 중"으로 보인다.
     * 카드의 phase·dwellSec 만 episode 의 가장 최근 이벤트 값으로(필터 질의와 같게, 검토 S-6). 대표 이벤트·문장·클립은 그대로.
     * 카드가 ENDED 로 바뀐 체류({@code endedCards})는 건너뛴다 — 카드(가장 이른 ENDED)와 단계·머문 시간이 같은 이벤트에서 와야
     * 피드 카드와 같다(검토 N1: ENDED 가 여럿이면 카드는 처음 것인데 머문 시간은 나중 것이던 어긋남).
     */
    private List<Item> latestStay(Set<String> cameras, List<Item> items, Set<String> endedCards) {
        Set<String> episodes = new java.util.HashSet<>();
        for (Item i : items) {
            if (i.event().phase() != null && i.episodeKey() != null && !i.episodeKey().equals(i.event().eventId())
                    && !endedCards.contains(i.event().eventId())) {
                episodes.add(i.episodeKey());
            }
        }
        if (episodes.isEmpty()) {
            return items;
        }
        Map<String, SearchStore.EpisodeState> latest = store.episodeLatest(cameras, episodes);
        return items.stream().map(i -> {
            SearchStore.EpisodeState s = i.event().phase() == null ? null : latest.get(i.episodeKey());
            return s == null ? i : new Item(i.event().withStay(JdbcRenderInputStore.phase(s.phase()).name(),
                    com.spatialcam.server.event.JdbcEventFeedStore.dwellSec(s.dwellSec())),
                    i.score(), i.matchedBy(), i.episodeKey());
        }).toList();
    }

    /** 융합·접기 중간 결과. */
    record Ranked(String eventId, String episodeKey, Double score, List<String> matchedBy) {
    }
}
