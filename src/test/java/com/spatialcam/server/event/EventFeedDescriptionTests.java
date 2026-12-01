package com.spatialcam.server.event;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.spatialcam.server.search.KoreanSentenceRenderer;
import com.spatialcam.server.search.RenderInput;
import com.spatialcam.server.search.RenderInputStore;
import com.spatialcam.server.storage.ObjectStorage;

/** 6-3 E 검토 E-4: 한 이벤트의 렌더 예외가 피드 페이지 전체를 실패시키지 않는다 — 그 항목만 description null. */
class EventFeedDescriptionTests {

    @Test
    void aRenderFailureBlanksOnlyThatItemsDescription() {
        Instant at = Instant.parse("2026-11-24T10:00:00Z");
        EventFeedStore store = mock(EventFeedStore.class);
        when(store.recent(anyLong(), any(), anyInt())).thenReturn(List.of(row("good", at), row("bad", at.minusSeconds(1))));
        when(store.companions(anyLong(), any())).thenReturn(Map.of());
        RenderInput good = input("good");
        RenderInput bad = input("bad");
        RenderInputStore inputs = mock(RenderInputStore.class);
        when(inputs.loadAll(any())).thenReturn(Map.of("good", good, "bad", bad));
        KoreanSentenceRenderer renderer = mock(KoreanSentenceRenderer.class);
        when(renderer.render(argThat(in -> in != null && "good".equals(in.eventId()))))
                .thenReturn(new KoreanSentenceRenderer.Rendered("사람이 넘어졌다.", "h"));
        when(renderer.render(argThat(in -> in != null && "bad".equals(in.eventId()))))
                .thenThrow(new IllegalStateException("broken data"));

        List<EventFeedService.EventResult> feed = new EventFeedService(store, mock(ObjectStorage.class), inputs, renderer)
                .recent(1, null, 20);

        assertThat(feed).extracting(EventFeedService.EventResult::eventId).containsExactly("good", "bad");
        assertThat(feed.get(0).description()).isEqualTo("사람이 넘어졌다.");
        assertThat(feed.get(1).description()).isNull();
    }

    private static EventFeedStore.FeedRow row(String id, Instant at) {
        return new EventFeedStore.FeedRow(id, "cam-1", 2, 0, at, null, null, null, null, null, null, null, null, false);
    }

    private static RenderInput input(String id) {
        return new RenderInput(id, "cam-1", 2, null, null, false, null, new RenderInput.Party(0, null, null, null),
                List.of(), 0);
    }
}
