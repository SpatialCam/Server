package com.spatialcam.server.search;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ThreadPoolExecutor;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;

import com.spatialcam.server.event.EventFeedService;

/**
 * 검색 결과의 체류 대표(검색 조건 필터 12-08) — 의미 순위가 STARTED 를 맞혀도 카드는 피드와 같은 ENDED. 스위치
 * {@code spatialcam.feed.fold-stays=false} 면 이전 동작(맞힌 id 그대로, 저장소에 묻지도 않는다). 그리고 응답 interpreted 가 실제 검색
 * 조건과 같은지(검토 N5). Spring·컨테이너 없이.
 */
class SearchServiceStayTests {

    static final String QUERY = "바닥에 누운 사람";   // 조건 낱말 없는 의미 질의
    final ThreadPoolExecutor pool = SearchService.clipPool(2, 4);
    final SearchStore store = mock(SearchStore.class);
    final EventFeedService feed = mock(EventFeedService.class);

    @AfterEach
    void tearDown() {
        pool.shutdownNow();
    }

    @Test
    void theStayCardIsTheEndedEventLikeTheFeed() {
        SearchService service = service();

        service.search(1, QUERY, null);

        verify(store).stayEnds(Set.of("cam-1"), List.of("st"));             // 체류(episode ≠ 자기 id)만 묻는다
        assertThat(shown()).containsExactly("en", "fall");                   // 자리는 그대로, 체류만 ENDED 로
    }

    @Test
    void withTheSwitchOffTheMatchedEventIsShownAsBefore() {
        SearchService service = service();
        service.foldStays(false);

        service.search(1, QUERY, null);

        verify(store, never()).stayEnds(any(), any());
        assertThat(shown()).containsExactly("st", "fall");
    }

    /**
     * 검토 N1: 카드가 ENDED 로 바뀐 체류는 그 ENDED 의 단계·머문 시간 그대로 — "episode 최신 값" 으로 덮지 않는다(ENDED 가 여럿이면 카드는
     * 처음 ENDED, 머문 시간은 나중 ENDED 이던 어긋남). ENDED 가 없는 체류(머무는 중)만 최신 값을 맞춘다.
     */
    @Test
    void anEndedCardKeepsItsOwnPhaseAndDwell() {
        SearchService service = service();
        when(feed.byIds(anyLong(), any())).thenReturn(List.of(stay("en", "ENDED", 1800.0)));
        when(store.episodeLatest(any(), any())).thenReturn(Map.of("ep-1", new SearchStore.EpisodeState("2", "2400")));

        SearchService.Result result = service.search(1, QUERY, null);

        verify(store, never()).episodeLatest(any(), any());
        assertThat(result.items().get(0).event().dwellSec()).isEqualTo(1800.0);
    }

    @Test
    void anOngoingStayStillTakesTheLatestPhaseAndDwell() {
        SearchService service = service();
        when(store.stayEnds(any(), any())).thenReturn(Map.of());
        when(feed.byIds(anyLong(), any())).thenReturn(List.of(stay("st", "STARTED", 60.0)));

        service.search(1, QUERY, null);

        verify(store).episodeLatest(Set.of("cam-1"), Set.of("ep-1"));
    }

    /**
     * 검토 N5: 응답 interpreted 와 실제 검색 조건이 같다. 종류가 UNKNOWN_DETECTED 뿐이면 필터만 질의라 의미 문장을 비우고(임베딩 없음),
     * 색인되는 종류와 함께 의미 문장이 있으면 의미 검색이 찾을 수 없는 UNKNOWN_DETECTED 를 뺀다.
     */
    @Test
    void theInterpretationShownIsWhatWasSearched() {
        EmbeddingClient embedder = mock(EmbeddingClient.class);
        when(embedder.embedQuery(any())).thenReturn(new float[4]);
        when(embedder.embedClipQuery(any())).thenReturn(new float[3]);
        QdrantClient qdrant = mock(QdrantClient.class);
        when(qdrant.queryBatch(anyList())).thenAnswer(inv -> ((List<?>) inv.getArgument(0)).stream()
                .map(q -> List.<QdrantClient.ScoredPoint>of()).toList());
        ParsedQuery strangerWithText = new ParsedQuery(null, null, null, "들고 간 가방", List.of())
                .withConditions(List.of("UNKNOWN_DETECTED"), List.of(), List.of());
        SearchService.Result alone = service(strangerWithText, embedder, qdrant).search(1, "낯선 사람이 들고 간 가방", null);
        assertThat(alone.parsed().types()).containsExactly("UNKNOWN_DETECTED");
        assertThat(alone.parsed().text()).isEmpty();
        verify(embedder, never()).embedQuery(any());
        verify(store).newest(eq(Set.of("cam-1")), any(), any(), any(), any(), any(),
                eq(new SearchStore.Conditions(Set.of(4), Set.of(), List.of())), anyInt());

        ParsedQuery fallOrStranger = new ParsedQuery(null, null, null, "현관에서", List.of())
                .withConditions(List.of("FALL", "UNKNOWN_DETECTED"), List.of(), List.of());
        SearchService.Result both = service(fallOrStranger, embedder, qdrant).search(1, "현관에서 넘어지거나 낯선 사람", null);
        assertThat(both.parsed().types()).containsExactly("FALL");
        assertThat(both.parsed().text()).isEqualTo("현관에서");
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<QdrantClient.VectorQuery>> queries = ArgumentCaptor.forClass(List.class);
        verify(qdrant).queryBatch(queries.capture());
        assertThat(queries.getValue()).allSatisfy(q -> assertThat(q.filter().types()).containsExactly(2));

        // 의미 문장이 없으면 Postgres 가 둘 다 찾는다 — 그대로
        ParsedQuery filterOnly = fallOrStranger.withText("");
        assertThat(SearchService.searchable(filterOnly)).isEqualTo(filterOnly);
    }

    private static EventFeedService.EventResult stay(String id, String phase, Double dwell) {
        return new EventFeedService.EventResult(id, "cam-1", "LOITERING", 1, 0, java.time.Instant.EPOCH, "", null, null,
                null, null, false, List.of(), phase, dwell, null, null, null, null);
    }

    @SuppressWarnings("unchecked")
    private List<String> shown() {
        ArgumentCaptor<List<String>> ids = ArgumentCaptor.forClass(List.class);
        verify(feed).byIds(eq(1L), ids.capture());
        return ids.getValue();
    }

    private SearchService service() {
        when(store.ownedCameras(anyLong())).thenReturn(Set.of("cam-1"));
        when(store.stayEnds(any(), any())).thenReturn(Map.of("st", "en"));
        when(feed.byIds(anyLong(), any())).thenReturn(List.of());
        QdrantClient qdrant = mock(QdrantClient.class);
        when(qdrant.queryBatch(anyList())).thenAnswer(inv -> ((List<?>) inv.getArgument(0)).stream()
                .map(q -> List.of(new QdrantClient.ScoredPoint("st", 0.9, "ep-1"),
                        new QdrantClient.ScoredPoint("fall", 0.8, "fall")))
                .toList());
        EmbeddingClient embedder = mock(EmbeddingClient.class);
        when(embedder.embedQuery(any())).thenReturn(new float[4]);
        when(embedder.embedClipQuery(any())).thenReturn(new float[3]);
        return build(new RuleBasedQueryInterpreter(new QueryParser()), embedder, qdrant);
    }

    /** 해석 결과를 고정한 서비스(LLM 이 낼 수 있는 모양을 규칙 없이). */
    private SearchService service(ParsedQuery interpreted, EmbeddingClient embedder, QdrantClient qdrant) {
        when(store.ownedCameras(anyLong())).thenReturn(Set.of("cam-1"));
        when(feed.byIds(anyLong(), any())).thenReturn(List.of());
        return build(ctx -> new Interpretation(interpreted, Interpretation.Source.LLM, null), embedder, qdrant);
    }

    private SearchService build(QueryInterpreter interpreter, EmbeddingClient embedder, QdrantClient qdrant) {
        return new SearchService(interpreter, store, feed,
                new RagProperties(true, false, 5,
                        new RagProperties.Embedding(URI.create("http://unused"), Duration.ofSeconds(1),
                                Duration.ofMillis(1500), Duration.ofSeconds(1)),
                        new RagProperties.Qdrant(URI.create("http://unused"), null, "events", Duration.ofSeconds(1),
                                Duration.ofSeconds(1)),
                        new RagProperties.Indexing(Duration.ZERO, Duration.ofMinutes(5), 32, Duration.ofSeconds(5),
                                Duration.ofMinutes(10), 5, Duration.ZERO, true, true, 8),
                        new RagProperties.Query(5, Duration.ZERO)),
                provider(embedder), provider(qdrant), provider(null), pool);
    }

    @SuppressWarnings("unchecked")
    private static <T> ObjectProvider<T> provider(T value) {
        ObjectProvider<T> p = mock(ObjectProvider.class);
        when(p.getObject()).thenReturn(value);
        when(p.getIfAvailable()).thenReturn(value);
        return p;
    }
}
