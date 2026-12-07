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
import com.spatialcam.server.storage.ObjectStorageException;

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

        List<EventFeedService.EventResult> feed = new EventFeedService(store, new ClipPlayStart(8, 3), mock(ObjectStorage.class), inputs, renderer, mock(com.spatialcam.server.recording.RecordingService.class))
                .recent(1, null, 20);

        assertThat(feed).extracting(EventFeedService.EventResult::eventId).containsExactly("good", "bad");
        assertThat(feed.get(0).description()).isEqualTo("사람이 넘어졌다.");
        assertThat(feed.get(1).description()).isNull();
    }

    @Test
    void aLinkSigningFailureBlanksOnlyTheLinks() {
        // AWS 역할 자격 증명을 받지 못함(역할 미연결·IMDS 장애) — 피드 전체가 500 이 되지 않고 링크만 null
        Instant at = Instant.parse("2026-11-24T10:00:00Z");
        EventFeedStore store = mock(EventFeedStore.class);
        when(store.recent(anyLong(), any(), anyInt())).thenReturn(List.of(new EventFeedStore.FeedRow("clip", "cam-1", 2, 0,
                at, null, null, "clips/clip.mp4", "video/mp4", at.minusSeconds(5), null, at, "keyframes/clip.jpg",
                "snap/clip.jpg", false, null, null, null, null, null, null, null)));
        when(store.companions(anyLong(), any())).thenReturn(Map.of());
        RenderInputStore inputs = mock(RenderInputStore.class);
        when(inputs.loadAll(any())).thenReturn(Map.of("clip", input("clip")));
        KoreanSentenceRenderer renderer = mock(KoreanSentenceRenderer.class);
        when(renderer.render(any())).thenReturn(new KoreanSentenceRenderer.Rendered("사람이 넘어졌다.", "h"));
        ObjectStorage storage = mock(ObjectStorage.class);
        when(storage.downloadUrl(any())).thenThrow(new ObjectStorageException("presign failed", new RuntimeException()));

        List<EventFeedService.EventResult> feed = new EventFeedService(store, new ClipPlayStart(8, 3), storage, inputs, renderer, mock(com.spatialcam.server.recording.RecordingService.class)).recent(1, null, 20);

        assertThat(feed).hasSize(1);
        assertThat(feed.get(0).clip()).isNotNull();
        assertThat(feed.get(0).clip().url()).isNull();
        assertThat(feed.get(0).clip().keyframeUrl()).isNull();
        assertThat(feed.get(0).clip().contentType()).isEqualTo("video/mp4");
        assertThat(feed.get(0).snapshotUrl()).isNull();
        assertThat(feed.get(0).description()).isEqualTo("사람이 넘어졌다.");
    }

    @Test
    void aPosterSigningFailureBlanksOnlyThePoster() {
        // 체류 포스터(recording.posterUrl, 5738a0c)도 같은 규칙 — 서명 실패면 그 링크만 null, recording 의 나머지는 그대로
        Instant at = Instant.parse("2026-11-24T10:00:00Z");
        EventFeedStore store = mock(EventFeedStore.class);
        when(store.recent(anyLong(), any(), anyInt())).thenReturn(List.of(new EventFeedStore.FeedRow("ended", "cam-1", 1, 0,
                at, null, null, null, null, null, null, null, null, null, false, "LOITERING_PHASE_ENDED", 30.0, null, null,
                null, null, null)));
        when(store.companions(anyLong(), any())).thenReturn(Map.of());
        RenderInputStore inputs = mock(RenderInputStore.class);
        when(inputs.loadAll(any())).thenReturn(Map.of());
        com.spatialcam.server.recording.RecordingService recordings = mock(com.spatialcam.server.recording.RecordingService.class);
        when(recordings.forEvents(any())).thenReturn(Map.of("ended", new com.spatialcam.server.recording.RecordingService.Recording(
                "/api/events/ended/hls/index.m3u8", false, 2.0, 30.0, "keyframes/started.jpg")));
        ObjectStorage storage = mock(ObjectStorage.class);
        when(storage.downloadUrl(any())).thenThrow(new ObjectStorageException("presign failed", new RuntimeException()));

        List<EventFeedService.EventResult> feed = new EventFeedService(store, new ClipPlayStart(8, 3), storage, inputs,
                mock(KoreanSentenceRenderer.class), recordings).recent(1, null, 20);

        assertThat(feed).hasSize(1);
        EventFeedService.EventResult.Recording rec = feed.get(0).recording();
        assertThat(rec).isNotNull();
        assertThat(rec.posterUrl()).isNull();
        assertThat(rec.hls()).isEqualTo("/api/events/ended/hls/index.m3u8");
        assertThat(rec.outSec()).isEqualTo(30.0);
    }

    @Test
    void oneKeyIsSignedOncePerPage() {
        // STARTED 의 clip.keyframeUrl · STARTED poster · ENDED poster 가 같은 key — 한 번만 서명해 같은 URL(브라우저 캐시 한 장)
        Instant at = Instant.parse("2026-11-24T10:00:00Z");
        EventFeedStore store = mock(EventFeedStore.class);
        when(store.recent(anyLong(), any(), anyInt())).thenReturn(List.of(
                new EventFeedStore.FeedRow("ended", "cam-1", 1, 0, at, null, null, null, null, null, null, null, null, null,
                        false, "LOITERING_PHASE_ENDED", 30.0, null, null, null, null, null),
                new EventFeedStore.FeedRow("started", "cam-1", 1, 0, at.minusSeconds(30), null, null, "clips/s.mp4",
                        "video/mp4", at.minusSeconds(33), null, at.minusSeconds(30), "keyframes/s.jpg", null, false,
                        "LOITERING_PHASE_STARTED", 0.0, null, null, null, null, null)));
        when(store.companions(anyLong(), any())).thenReturn(Map.of());
        RenderInputStore inputs = mock(RenderInputStore.class);
        when(inputs.loadAll(any())).thenReturn(Map.of());
        com.spatialcam.server.recording.RecordingService recordings = mock(com.spatialcam.server.recording.RecordingService.class);
        when(recordings.forEvents(any())).thenReturn(Map.of(
                "ended", new com.spatialcam.server.recording.RecordingService.Recording("/e", false, 2.0, 30.0, "keyframes/s.jpg"),
                "started", new com.spatialcam.server.recording.RecordingService.Recording("/s", false, 2.0, 30.0, "keyframes/s.jpg")));
        ObjectStorage storage = mock(ObjectStorage.class);
        java.util.concurrent.atomic.AtomicInteger n = new java.util.concurrent.atomic.AtomicInteger();
        when(storage.downloadUrl(any())).thenAnswer(inv -> "https://s3/" + inv.getArgument(0) + "?sig=" + n.incrementAndGet());

        List<EventFeedService.EventResult> feed = new EventFeedService(store, new ClipPlayStart(8, 3), storage, inputs,
                mock(KoreanSentenceRenderer.class), recordings).recent(1, null, 20);

        String frame = feed.get(1).clip().keyframeUrl();
        assertThat(frame).startsWith("https://s3/keyframes/s.jpg");
        assertThat(feed.get(1).recording().posterUrl()).isEqualTo(frame);
        assertThat(feed.get(0).recording().posterUrl()).isEqualTo(frame);
        org.mockito.Mockito.verify(storage, org.mockito.Mockito.times(1)).downloadUrl("keyframes/s.jpg");
    }

    /**
     * 체류 카드 합치기(12-07 사용자 결정 2): ENDED 에 자기 수정본이 없으면 같은 체류 STARTED(stayStartId)의 수정본을 보여 준다.
     * ENDED 에 수정본이 있으면 그것이 이기고, 둘 다 없으면 ENDED 의 자동 문장. STARTED 의 입력은 같은 조회에 얹어 한 번에 읽는다.
     */
    @Test
    void anEndedCardShowsItsStartsEditedDescriptionUnlessItHasItsOwn() {
        Instant at = Instant.parse("2026-11-24T10:00:00Z");
        EventFeedStore store = mock(EventFeedStore.class);
        when(store.recent(anyLong(), any(), anyInt())).thenReturn(List.of(
                ended("inherits", at, "inherits-start"),
                ended("own", at.minusSeconds(1), "own-start"),
                ended("plain", at.minusSeconds(2), "plain-start"),
                ended("alone", at.minusSeconds(3), null)));
        when(store.companions(anyLong(), any())).thenReturn(Map.of());
        RenderInputStore inputs = mock(RenderInputStore.class);
        org.mockito.ArgumentCaptor<java.util.Collection<String>> asked = org.mockito.ArgumentCaptor.captor();
        when(inputs.loadAll(asked.capture())).thenReturn(Map.of(
                "inherits", stay("inherits", null), "inherits-start", stay("inherits-start", "소파에서 책을 읽었다"),
                "own", stay("own", "책을 다 읽고 일어났다"), "own-start", stay("own-start", "소파에서 책을 읽었다"),
                "plain", stay("plain", null), "plain-start", stay("plain-start", "  "),
                "alone", stay("alone", null)));
        KoreanSentenceRenderer renderer = mock(KoreanSentenceRenderer.class);
        when(renderer.render(any())).thenAnswer(inv -> {
            RenderInput in = inv.getArgument(0);
            String sentence = in.tagOverride() != null && !in.tagOverride().isBlank()
                    ? in.tagOverride().strip() : "자동 문장 " + in.eventId();
            return new KoreanSentenceRenderer.Rendered(sentence, "h");
        });

        List<EventFeedService.EventResult> feed = new EventFeedService(store, new ClipPlayStart(8, 3), mock(ObjectStorage.class),
                inputs, renderer, mock(com.spatialcam.server.recording.RecordingService.class)).recent(1, null, 20);

        assertThat(feed).extracting(EventFeedService.EventResult::eventId).containsExactly("inherits", "own", "plain", "alone");
        assertThat(feed).extracting(EventFeedService.EventResult::description).containsExactly(
                "소파에서 책을 읽었다", "책을 다 읽고 일어났다", "자동 문장 plain", "자동 문장 alone");
        assertThat(feed.get(0).stayStart())
                .isEqualTo(new EventFeedService.EventResult.StayStart("inherits-start", at.minusSeconds(60)));
        assertThat(feed.get(3).stayStart()).isNull();
        // 한 번의 조회로 페이지의 이벤트 + 그 체류들의 STARTED
        assertThat(asked.getAllValues()).hasSize(1);
        assertThat(asked.getValue()).containsExactlyInAnyOrder("inherits", "own", "plain", "alone", "inherits-start",
                "own-start", "plain-start");
    }

    private static EventFeedStore.FeedRow ended(String id, Instant at, String startId) {
        return new EventFeedStore.FeedRow(id, "cam-1", 1, 0, at, null, null, null, null, null, null, null, null, null, false,
                "LOITERING_PHASE_ENDED", 30.0, null, null, null, startId, startId == null ? null : at.minusSeconds(60));
    }

    private static RenderInput stay(String id, String override) {
        return new RenderInput(id, "cam-1", 1, RenderInput.Phase.ENDED, 30.0, false, null,
                new RenderInput.Party(0, null, null, null), List.of(), 0, List.of(), override);
    }

    private static EventFeedStore.FeedRow row(String id, Instant at) {
        return new EventFeedStore.FeedRow(id, "cam-1", 2, 0, at, null, null, null, null, null, null, null, null, null, false, null, null, null, null, null, null, null);
    }

    private static RenderInput input(String id) {
        return new RenderInput(id, "cam-1", 2, null, null, false, null, new RenderInput.Party(0, null, null, null),
                List.of(), 0);
    }
}
