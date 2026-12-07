package com.spatialcam.server.clip;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.isA;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;

import com.google.protobuf.ByteString;
import com.spatialcam.edge.event.v1.ClipHeader;
import com.spatialcam.server.storage.ObjectStorage;

/**
 * 클립 저장 뒤 신호(12-05): 대표 프레임이 있으면 {@link StayFrameStored} 도 — 같은 체류의 다른 카드가 포스터를 받게. 프레임이 없으면
 * ClipStored 만. 신호 실패는 클립 저장(반환값·ack)을 막지 않는다. 행 저장이 실패하면 신호는 하나도 없다. 체류 판정·카메라 격리·묶음·롤백은
 * 받는 쪽(StreamTests).
 */
class ClipIngestSignalTests {

    private final ObjectStorage storage = mock(ObjectStorage.class);
    private final ClipStore clips = mock(ClipStore.class);
    private final ApplicationEventPublisher events = mock(ApplicationEventPublisher.class);
    private final ClipIngest ingest = new ClipIngest(storage, clips, events);

    @Test
    void aClipWithAFramePublishesTheStayFrameSignal() {
        when(clips.save(any())).thenReturn(ClipStore.Saved.FIRST);

        assertThat(ingest.commit(header(true), Path.of("unused"))).isTrue();

        verify(events).publishEvent(new ClipStored("cam-1-1-0", "cam-1"));
        verify(events).publishEvent(new StayFrameStored("cam-1-1-0", "cam-1"));
    }

    @Test
    void aClipWithoutAFramePublishesNoStayFrameSignal() {
        when(clips.save(any())).thenReturn(ClipStore.Saved.FIRST);

        ingest.commit(header(false), Path.of("unused"));

        verify(events).publishEvent(new ClipStored("cam-1-1-0", "cam-1"));
        verify(events, never()).publishEvent(isA(StayFrameStored.class));
    }

    @Test
    void aFailingSignalNeverFailsTheClip() {
        when(clips.save(any())).thenReturn(ClipStore.Saved.AGAIN);   // 재전송
        doThrow(new IllegalStateException("listener broke")).when(events).publishEvent(any(Object.class));

        assertThat(ingest.commit(header(true), Path.of("unused"))).isFalse();
    }

    @Test
    void aFailedRowSaveSendsNoSignal() {
        when(clips.save(any())).thenThrow(new IllegalStateException("db down"));

        assertThatThrownBy(() -> ingest.commit(header(true), Path.of("unused")))   // 엣지가 재전송한다
                .isInstanceOf(IllegalStateException.class);

        verify(events, never()).publishEvent(any(Object.class));
        verify(storage).put(anyString(), any(byte[].class), anyString());   // 프레임 오브젝트는 올라갔지만 신호는 없다
    }

    private static ClipHeader header(boolean frame) {
        ClipHeader.Builder h = ClipHeader.newBuilder().setEventId("cam-1-1-0").setCameraId("cam-1")
                .setContentType("video/mp4").setTotalBytes(10);
        if (frame) {
            h.setKeyframeJpeg(ByteString.copyFrom(new byte[] {(byte) 0xFF, (byte) 0xD8}));
        }
        return h.build();
    }
}
