package com.spatialcam.server.search;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;

import com.spatialcam.server.event.EventFeedService;

/**
 * 질의 임베딩 bulkhead 를 지나는 검색(6-4 k6 후속) — Spring·컨테이너 없이. 자리가 차면 임베딩 서비스에 닿기 전에 503 BUSY,
 * 끝나거나 실패하면 자리를 돌려준다.
 */
class SearchServiceGateTests {

    static final String QUERY = "바닥에 누운 사람";   // 조건 낱말이 없는 의미 질의(넘어진 = 종류 조건, 12-08)

    final CountDownLatch entered = new CountDownLatch(1);
    final CountDownLatch release = new CountDownLatch(1);
    ThreadPoolExecutor pool = SearchService.clipPool(2, 4);

    @AfterEach
    void tearDown() {
        release.countDown();
        pool.shutdownNow();
    }

    @Test
    void aSearchPastTheLimitIsRefusedBeforeReachingTheEmbeddingService() throws Exception {
        ScriptedEmbedder embedder = new ScriptedEmbedder(() -> {
            entered.countDown();
            await(release);
            return new float[4];
        });
        SearchService service = service(embedder, new RagProperties.Query(1, Duration.ZERO));

        CompletableFuture<SearchService.Result> first = CompletableFuture.supplyAsync(() -> service.search(1, QUERY, null));
        assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();   // 첫 검색이 자리를 잡고 임베딩 중

        long t0 = System.nanoTime();
        assertThatThrownBy(() -> service.search(1, QUERY, null)).isInstanceOfSatisfying(SearchUnavailableException.class,
                e -> assertThat(e.kind()).isEqualTo(SearchUnavailableException.Kind.BUSY));
        assertThat(Duration.ofNanos(System.nanoTime() - t0)).isLessThan(Duration.ofMillis(500));
        assertThat(embedder.textCalls.get()).isEqualTo(1);           // 거절된 검색은 임베딩을 부르지 않았다
        assertThat(embedder.clipCalls.get()).isLessThanOrEqualTo(1);

        release.countDown();
        first.get(5, TimeUnit.SECONDS);
        service.search(1, QUERY, null);                              // 자리가 돌아와 다음 검색은 지나간다
        assertThat(embedder.textCalls.get()).isEqualTo(2);
    }

    @Test
    void aFailedEmbeddingGivesTheSlotBack() {
        AtomicInteger n = new AtomicInteger();
        ScriptedEmbedder embedder = new ScriptedEmbedder(() -> {
            switch (n.incrementAndGet()) {
                case 1 -> throw new RagDependencyException("embedding", "embed-text", 503);
                case 2 -> throw new IllegalStateException("unexpected");
                default -> {
                    return new float[4];
                }
            }
        });
        SearchService service = service(embedder, new RagProperties.Query(1, Duration.ZERO));

        assertThatThrownBy(() -> service.search(1, QUERY, null)).isInstanceOfSatisfying(SearchUnavailableException.class,
                e -> assertThat(e.kind()).isEqualTo(SearchUnavailableException.Kind.UNAVAILABLE));
        assertThatThrownBy(() -> service.search(1, QUERY, null)).isInstanceOf(IllegalStateException.class);
        service.search(1, QUERY, null);   // 두 번의 실패 뒤에도 자리 하나가 남아 있다
        assertThat(n.get()).isEqualTo(3);
    }

    /** 텍스트가 끝나도 CLIP 을 기다리는 동안은 자리를 놓지 않는다 — 임베딩 서비스의 CLIP 줄도 자리 수로 묶인다. */
    @Test
    void theSlotIsHeldWhileTheClipQueryIsStillRunning() throws Exception {
        ScriptedEmbedder embedder = new ScriptedEmbedder(() -> new float[4], () -> {
            entered.countDown();
            await(release);
            return new float[3];
        });
        SearchService service = service(embedder, new RagProperties.Query(1, Duration.ZERO));

        CompletableFuture<SearchService.Result> first = CompletableFuture.supplyAsync(() -> service.search(1, QUERY, null));
        assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();   // 텍스트는 끝났고 CLIP 이 도는 중
        assertThatThrownBy(() -> service.search(1, QUERY, null)).isInstanceOfSatisfying(SearchUnavailableException.class,
                e -> assertThat(e.kind()).isEqualTo(SearchUnavailableException.Kind.BUSY));

        release.countDown();
        first.get(5, TimeUnit.SECONDS);
        service.search(1, QUERY, null);
        assertThat(embedder.clipCalls.get()).isEqualTo(2);
    }

    /**
     * 해석기에 넘기는 맥락(검토 S-5·S-2): 카메라가 없으면 remote=false(외부로 보내지 않음), 있으면 remote=true + 요청자 id.
     * 해석된 이름은 등록 표기로(검토 N-7).
     */
    @Test
    void interpreterContextCarriesCallerAndRemoteAndNamesComeBackInRegisteredSpelling() {
        List<QueryContext> seen = new java.util.concurrent.CopyOnWriteArrayList<>();
        QueryInterpreter capturing = ctx -> {
            seen.add(ctx);
            return new Interpretation(new ParsedQuery(null, null, null, "", List.of("jisu")), Interpretation.Source.LLM,
                    null);
        };
        SearchStore store = mock(SearchStore.class);
        when(store.ownedCameras(1L)).thenReturn(Set.of());
        when(store.ownedCameras(2L)).thenReturn(Set.of("cam-1"));
        when(store.profileNames(2L)).thenReturn(java.util.Map.of("Jisu", Set.of("p-1")));
        EventFeedService feed = mock(EventFeedService.class);
        when(feed.byIds(anyLong(), any())).thenReturn(List.of());
        SearchService service = new SearchService(capturing, store, feed, properties(new RagProperties.Query(1,
                Duration.ZERO)), provider(null), provider(null), provider(null), pool);

        service.search(1, "jisu", null);
        SearchService.Result withCamera = service.search(2, "jisu", null);

        assertThat(seen).extracting(QueryContext::caller, QueryContext::remote)
                .containsExactly(org.assertj.core.groups.Tuple.tuple(1L, false), org.assertj.core.groups.Tuple.tuple(2L, true));
        assertThat(seen.get(1).names()).containsExactly("Jisu");
        assertThat(withCamera.parsed().people()).containsExactly("Jisu");
    }

    /**
     * 지표: 검색마다 결과 종류 하나(spatialcam.search{outcome}), 성공한 검색은 구간별 시간(spatialcam.search.stage{stage})과
     * 해석기(spatialcam.search.interpreter{source,reason}). 태그 값은 고정 열거값 — 검색어가 실리지 않는다.
     */
    @Test
    void searchesRecordTheirOutcomeStagesAndInterpreter() throws Exception {
        AtomicInteger n = new AtomicInteger();
        ScriptedEmbedder embedder = new ScriptedEmbedder(() -> {
            switch (n.incrementAndGet()) {
                case 1 -> throw new RagDependencyException("embedding", "embed-text", 503);
                case 2 -> throw new IllegalStateException("unexpected");
                case 3 -> {
                    entered.countDown();
                    await(release);
                    return new float[4];
                }
                default -> {
                    return new float[4];
                }
            }
        });
        SearchService service = service(embedder, new RagProperties.Query(1, Duration.ZERO));
        io.micrometer.core.instrument.simple.SimpleMeterRegistry registry = new io.micrometer.core.instrument.simple.SimpleMeterRegistry();
        service.metrics(new com.spatialcam.server.metrics.AppMetrics(registry));

        assertThatThrownBy(() -> service.search(1, QUERY, null)).isInstanceOf(SearchUnavailableException.class);
        assertThatThrownBy(() -> service.search(1, QUERY, null)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> service.search(1, " ", null)).isInstanceOf(com.spatialcam.server.common.InvalidRequestException.class);
        CompletableFuture<SearchService.Result> held = CompletableFuture.supplyAsync(() -> service.search(1, QUERY, null));
        assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
        assertThatThrownBy(() -> service.search(1, QUERY, null)).isInstanceOfSatisfying(SearchUnavailableException.class,
                e -> assertThat(e.kind()).isEqualTo(SearchUnavailableException.Kind.BUSY));
        release.countDown();
        assertThat(held.get(5, TimeUnit.SECONDS).noMatch()).isTrue();

        for (String outcome : List.of("unavailable", "error", "invalid", "busy", "no_match")) {
            assertThat(registry.get("spatialcam.search").tag("outcome", outcome).timer().count()).as(outcome).isEqualTo(1);
        }
        assertThat(registry.find("spatialcam.search").timers()).hasSize(5);
        // 성공한 한 번의 구간만(실패한 검색은 구간을 남기지 않는다)
        assertThat(registry.find("spatialcam.search.stage").timers())
                .extracting(t -> t.getId().getTag("stage"))
                .contains("names", "parse", "gate", "embed", "qdrant", "present");
        registry.find("spatialcam.search.stage").timers().forEach(t -> assertThat(t.count()).isEqualTo(1));
        // 해석기는 해석까지 간 검색마다(invalid 는 해석 전에 끝난다)
        assertThat(registry.get("spatialcam.search.interpreter").tag("source", "rule").tag("reason", "none").counter().count())
                .isEqualTo(4);
        registry.getMeters().forEach(m -> assertThat(m.getId().getTags()).noneMatch(t -> t.getValue().contains(QUERY)));
    }

    /** 지표 기록이 던져도 검색 결과·원래 예외가 그대로다(finally 의 기록이 덮지 않는다). */
    @Test
    void aBrokenRegistryChangesNoSearchResult() {
        AtomicInteger n = new AtomicInteger();
        ScriptedEmbedder embedder = new ScriptedEmbedder(() -> {
            if (n.incrementAndGet() == 1) {
                throw new RagDependencyException("embedding", "embed-text", 503);
            }
            return new float[4];
        });
        SearchService service = service(embedder, new RagProperties.Query(1, Duration.ZERO));
        io.micrometer.core.instrument.simple.SimpleMeterRegistry broken = new io.micrometer.core.instrument.simple.SimpleMeterRegistry();
        broken.config().meterFilter(new io.micrometer.core.instrument.config.MeterFilter() {
            @Override
            public io.micrometer.core.instrument.Meter.Id map(io.micrometer.core.instrument.Meter.Id id) {
                throw new IllegalStateException("registry broken");
            }
        });
        service.metrics(new com.spatialcam.server.metrics.AppMetrics(broken));

        assertThatThrownBy(() -> service.search(1, QUERY, null)).isInstanceOfSatisfying(SearchUnavailableException.class,
                e -> assertThat(e.kind()).isEqualTo(SearchUnavailableException.Kind.UNAVAILABLE));
        assertThat(service.search(1, QUERY, null).noMatch()).isTrue();
    }

    @Test
    void theClipPoolHasOneThreadPerSlot() {
        SearchService service = new SearchService(new RuleBasedQueryInterpreter(new QueryParser()), mock(SearchStore.class),
                mock(EventFeedService.class), properties(new RagProperties.Query(5, Duration.ZERO)), provider(null), provider(null),
                provider(null));
        try {
            ThreadPoolExecutor clip = (ThreadPoolExecutor) org.springframework.test.util.ReflectionTestUtils.getField(service, "clipQueries");
            assertThat(clip.getCorePoolSize()).isEqualTo(5);
            assertThat(clip.getMaximumPoolSize()).isEqualTo(5);
        } finally {
            service.shutdown();
        }
    }

    @Test
    void busyAnswersLikeUnavailableWithRetryAfter() {
        SearchController controller = new SearchController(mock(SearchService.class));

        ResponseEntity<ProblemDetail> busy = controller.unavailable(
                new SearchUnavailableException(SearchUnavailableException.Kind.BUSY, SearchService.UNAVAILABLE_DETAIL));
        ResponseEntity<ProblemDetail> down = controller.unavailable(
                new SearchUnavailableException(SearchUnavailableException.Kind.UNAVAILABLE, SearchService.UNAVAILABLE_DETAIL));

        assertThat(busy.getStatusCode().value()).isEqualTo(503);
        assertThat(busy.getHeaders().getFirst("Retry-After")).isEqualTo("1");
        assertThat(busy.getBody()).usingRecursiveComparison().isEqualTo(down.getBody());   // 본문은 같은 계약
        assertThat(down.getHeaders().getFirst("Retry-After")).isNull();
    }

    @Test
    void querySettingsAreValidatedAtStartup() {
        assertThatThrownBy(() -> new RagProperties.Query(0, Duration.ZERO)).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("spatialcam.rag.query.concurrency");
        assertThatThrownBy(() -> new RagProperties.Query(1, Duration.ofMillis(-1))).isInstanceOf(IllegalArgumentException.class);
        // max-wait + query-timeout(1.5 s) ≤ CLIP 대기 상한(2 s): 500 ms 까지 된다
        assertThat(properties(new RagProperties.Query(8, Duration.ofMillis(500))).query().maxWait()).isEqualTo(Duration.ofMillis(500));
        assertThatThrownBy(() -> properties(new RagProperties.Query(8, Duration.ofMillis(501))))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("spatialcam.rag.query.max-wait");
        assertThat(properties(null).query()).isEqualTo(RagProperties.Query.DEFAULTS);
    }

    @Test
    void theDefaultsBindFromProperties() {
        new org.springframework.boot.test.context.runner.ApplicationContextRunner()
                .withUserConfiguration(Props.class)
                .run(ctx -> assertThat(ctx.getBean(RagProperties.class).query()).isEqualTo(new RagProperties.Query(8, Duration.ofMillis(200))));
        new org.springframework.boot.test.context.runner.ApplicationContextRunner()
                .withUserConfiguration(Props.class)
                .withPropertyValues("spatialcam.rag.query.concurrency=3", "spatialcam.rag.query.max-wait=0")
                .run(ctx -> assertThat(ctx.getBean(RagProperties.class).query()).isEqualTo(new RagProperties.Query(3, Duration.ZERO)));
        new org.springframework.boot.test.context.runner.ApplicationContextRunner()
                .withUserConfiguration(Props.class)
                .withPropertyValues("spatialcam.rag.query.max-wait=2s")
                .run(ctx -> assertThat(ctx).hasFailed());
    }

    @org.springframework.context.annotation.Configuration(proxyBeanMethods = false)
    @org.springframework.boot.context.properties.EnableConfigurationProperties(RagProperties.class)
    static class Props {
    }

    // ---------------------------------------------------------------- helpers

    /** 텍스트·CLIP 질의를 대본대로(CLIP 기본 = 바로 3차원 벡터). */
    static final class ScriptedEmbedder extends EmbeddingClient {

        final Supplier<float[]> text;
        final Supplier<float[]> clip;
        final AtomicInteger textCalls = new AtomicInteger();
        final AtomicInteger clipCalls = new AtomicInteger();

        ScriptedEmbedder(Supplier<float[]> text) {
            this(text, () -> new float[3]);
        }

        ScriptedEmbedder(Supplier<float[]> text, Supplier<float[]> clip) {
            super(null, null);
            this.text = text;
            this.clip = clip;
        }

        @Override
        public float[] embedQuery(String query) {
            textCalls.incrementAndGet();
            return text.get();
        }

        @Override
        public float[] embedClipQuery(String query) {
            clipCalls.incrementAndGet();
            return clip.get();
        }
    }

    private SearchService service(EmbeddingClient embedder, RagProperties.Query query) {
        SearchStore store = mock(SearchStore.class);
        when(store.ownedCameras(anyLong())).thenReturn(Set.of("cam-1"));
        EventFeedService feed = mock(EventFeedService.class);
        when(feed.byIds(anyLong(), any())).thenReturn(List.of());
        QdrantClient qdrant = mock(QdrantClient.class);
        when(qdrant.queryBatch(anyList())).thenAnswer(inv -> ((List<?>) inv.getArgument(0)).stream()
                .map(q -> List.<QdrantClient.ScoredPoint>of()).toList());
        return new SearchService(new RuleBasedQueryInterpreter(new QueryParser()), store, feed, properties(query),
                provider(embedder), provider(qdrant), provider(null), pool);
    }

    private static RagProperties properties(RagProperties.Query query) {
        return new RagProperties(true, false, 5,
                new RagProperties.Embedding(URI.create("http://unused"), Duration.ofSeconds(1), Duration.ofMillis(1500),
                        Duration.ofSeconds(1)),
                new RagProperties.Qdrant(URI.create("http://unused"), null, "events", Duration.ofSeconds(1),
                        Duration.ofSeconds(1)),
                new RagProperties.Indexing(Duration.ZERO, Duration.ofMinutes(5), 32, Duration.ofSeconds(5),
                        Duration.ofMinutes(10), 5, Duration.ZERO, true, true, 8),
                query);
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await(10, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @SuppressWarnings("unchecked")
    private static <T> ObjectProvider<T> provider(T value) {
        ObjectProvider<T> p = mock(ObjectProvider.class);
        when(p.getObject()).thenReturn(value);
        when(p.getIfAvailable()).thenReturn(value);
        return p;
    }
}
