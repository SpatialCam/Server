package com.spatialcam.server.search;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.test.util.ReflectionTestUtils;

import com.spatialcam.server.event.EventFeedService;
import com.spatialcam.server.search.IndexingWorkerTests.FakeEmbedder;
import com.spatialcam.server.search.IndexingWorkerTests.Tracker;
import com.spatialcam.server.search.QdrantClient.VectorQuery;

/**
 * CLIP 질의 풀의 장애 분기(6-2 재검토 S4) — Spring·컨테이너 없이 SearchService 를 직접 만든다. 표시 단계(EventFeedService)는 빈
 * 목록을 돌려주므로 결과가 아니라 <b>Qdrant 에 무엇을 물었는가</b>(신호 수)와 503 여부를 본다.
 */
class SearchServiceClipTests {

    static final String QUERY = "바닥에 누운 사람";   // 조건 낱말이 없는 의미 질의(넘어진 = 종류 조건, 12-08)

    FakeEmbedder embedder;
    QdrantClient qdrant;
    ThreadPoolExecutor pool;
    CountDownLatch release = new CountDownLatch(1);

    @BeforeEach
    void setUp() {
        embedder = new FakeEmbedder(new Tracker());
        qdrant = mock(QdrantClient.class);
        when(qdrant.queryBatch(anyList())).thenAnswer(inv -> ((List<?>) inv.getArgument(0)).stream()
                .map(q -> List.<QdrantClient.ScoredPoint>of()).toList());
    }

    @AfterEach
    void tearDown() {
        release.countDown();
        if (pool != null) {
            pool.shutdownNow();
        }
    }

    @Test
    void aShutDownPoolSearchesWithTextOnlyWithoutWaiting() {
        pool = SearchService.clipPool(1, 1);
        pool.shutdown();

        long t0 = System.nanoTime();
        service(pool).search(1, QUERY, null);

        assertThat(askedSignals()).isEqualTo(1);
        assertThat(embedder.clipQueryCalls.get()).isZero();
        assertThat(Duration.ofNanos(System.nanoTime() - t0)).isLessThan(Duration.ofMillis(SearchService.CLIP_QUERY_WAIT_MS));
    }

    @Test
    void aFullQueueSearchesWithTextOnlyWithoutWaiting() {
        pool = SearchService.clipPool(1, 1);
        pool.execute(this::block);          // 스레드 점유
        pool.execute(() -> { });            // 대기열 가득

        long t0 = System.nanoTime();
        service(pool).search(1, QUERY, null);

        assertThat(askedSignals()).isEqualTo(1);
        assertThat(Duration.ofNanos(System.nanoTime() - t0)).isLessThan(Duration.ofMillis(SearchService.CLIP_QUERY_WAIT_MS));
    }

    /** deadline 까지 시작도 못 한 CLIP 질의는 나중에 차례가 와도 임베딩 서비스에 보내지 않는다. */
    @Test
    void anAbandonedClipQueryIsNeverSent() throws Exception {
        pool = SearchService.clipPool(1, 4);
        pool.execute(this::block);

        service(pool).search(1, QUERY, null);          // deadline(2 s)까지 기다린 뒤 텍스트만

        assertThat(askedSignals()).isEqualTo(1);
        release.countDown();
        pool.shutdown();
        assertThat(pool.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
        assertThat(embedder.clipQueryCalls.get()).isZero();
    }

    /** 인증·없음·timeout·과부하는 텍스트만으로 물어도 같다 — 재시도 없이 503. 400 만 텍스트로 다시 묻는다. */
    @ParameterizedTest
    @ValueSource(ints = {401, 403, 404, 408, 429})
    void nonRejectionFailuresAreNotRetriedWithTextOnly(int status) {
        pool = SearchService.clipPool(2, 4);
        when(qdrant.queryBatch(anyList())).thenThrow(new RagDependencyException("qdrant", "query-batch", status));

        assertThatThrownBy(() -> service(pool).search(1, QUERY, null))
                .isInstanceOf(SearchUnavailableException.class);
        verify(qdrant, times(1)).queryBatch(anyList());
    }

    @Test
    void aRejectedImageQueryIsRetriedWithTextOnly() {
        pool = SearchService.clipPool(2, 4);
        when(qdrant.queryBatch(anyList())).thenAnswer(inv -> {
            List<?> queries = inv.getArgument(0);
            if (queries.size() > 1) {
                throw new RagDependencyException("qdrant", "query-batch", 400);
            }
            return List.of(List.of());
        });

        service(pool).search(1, QUERY, null);

        ArgumentCaptor<List<VectorQuery>> asked = listCaptor();
        verify(qdrant, times(2)).queryBatch(asked.capture());
        assertThat(asked.getAllValues()).extracting(List::size).containsExactly(3, 1);
    }

    @Test
    void noClipPoolIsCreatedWhenRagIsDisabled() {
        SearchService off = new SearchService(new RuleBasedQueryInterpreter(new QueryParser()), mock(SearchStore.class), mock(EventFeedService.class),
                properties(false), provider(embedder), provider(qdrant), provider(null));

        assertThat(ReflectionTestUtils.getField(off, "clipQueries")).isNull();
        off.shutdown();   // 풀이 없어도 종료는 조용히
    }

    // ---------------------------------------------------------------- helpers

    private void block() {
        try {
            release.await(10, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private int askedSignals() {
        ArgumentCaptor<List<VectorQuery>> asked = listCaptor();
        verify(qdrant).queryBatch(asked.capture());
        return asked.getValue().size();
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static ArgumentCaptor<List<VectorQuery>> listCaptor() {
        return (ArgumentCaptor) ArgumentCaptor.forClass(List.class);
    }

    private SearchService service(ThreadPoolExecutor clipPool) {
        SearchStore store = mock(SearchStore.class);
        when(store.ownedCameras(anyLong())).thenReturn(Set.of("cam-1"));
        EventFeedService feed = mock(EventFeedService.class);
        when(feed.byIds(anyLong(), any())).thenReturn(List.of());
        return new SearchService(new RuleBasedQueryInterpreter(new QueryParser()), store, feed, properties(true), provider(embedder), provider(qdrant),
                provider(null), clipPool);
    }

    private static RagProperties properties(boolean enabled) {
        return new RagProperties(enabled, false, 5,
                new RagProperties.Embedding(URI.create("http://unused"), Duration.ofSeconds(1), Duration.ofSeconds(1),
                        Duration.ofSeconds(1)),
                new RagProperties.Qdrant(URI.create("http://unused"), null, "events", Duration.ofSeconds(1),
                        Duration.ofSeconds(1)),
                new RagProperties.Indexing(Duration.ZERO, Duration.ofMinutes(5), 32, Duration.ofSeconds(5),
                        Duration.ofMinutes(10), 5, Duration.ZERO, true, true, 8), RagProperties.Query.DEFAULTS);
    }

    @SuppressWarnings("unchecked")
    private static <T> ObjectProvider<T> provider(T value) {
        ObjectProvider<T> p = mock(ObjectProvider.class);
        when(p.getObject()).thenReturn(value);
        when(p.getIfAvailable()).thenReturn(value);
        return p;
    }
}
