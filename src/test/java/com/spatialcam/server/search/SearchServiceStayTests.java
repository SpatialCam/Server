package com.spatialcam.server.search;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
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
 * {@code spatialcam.feed.fold-stays=false} 면 이전 동작(맞힌 id 그대로, 저장소에 묻지도 않는다). Spring·컨테이너 없이.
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
        return new SearchService(new RuleBasedQueryInterpreter(new QueryParser()), store, feed,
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
