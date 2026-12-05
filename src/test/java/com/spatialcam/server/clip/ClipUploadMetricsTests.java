package com.spatialcam.server.clip;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.nio.file.Path;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.google.protobuf.ByteString;
import com.spatialcam.edge.event.v1.Ack;
import com.spatialcam.edge.event.v1.ClipChunk;
import com.spatialcam.edge.event.v1.ClipHeader;
import com.spatialcam.edge.event.v1.SegmentEnd;
import com.spatialcam.server.device.DeviceTestCredentials;
import com.spatialcam.server.metrics.AppMetrics;
import com.spatialcam.server.storage.ObjectStorageException;

import io.grpc.Status;
import io.grpc.stub.StreamObserver;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

/** 클립·조각 수신 결과가 spatialcam.ingest{kind,result} 로 하나씩 세어지는지(수신기 단위, 저장은 mock). */
class ClipUploadMetricsTests {

    static final String CAMERA = DeviceTestCredentials.CAMERA;
    static final String RUN = CAMERA + "-1762200000000-r1";

    @TempDir
    Path staging;

    SimpleMeterRegistry registry;
    AppMetrics metrics;
    ClipIngest clips;
    SegmentIngest segments;

    @BeforeEach
    void setUp() {
        registry = new SimpleMeterRegistry();
        metrics = new AppMetrics(registry);
        clips = mock(ClipIngest.class);
        segments = mock(SegmentIngest.class);
    }

    @Test
    void storedAndRetransmittedClipsAndSegmentsAreCountedWithTheirBytes() {
        when(clips.commit(any(), any())).thenReturn(true, false);
        when(segments.commit(any(), any())).thenReturn(true);

        upload(clip(1000), 1000);
        upload(clip(1000), 1000);
        upload(segment(500), 500);

        assertThat(count("clip", "stored")).isEqualTo(1);
        assertThat(count("clip", "duplicate")).isEqualTo(1);
        assertThat(count("segment", "stored")).isEqualTo(1);
        assertThat(registry.get("spatialcam.ingest.bytes").tag("kind", "clip").summary().totalAmount()).isEqualTo(2000);
        assertThat(registry.get("spatialcam.ingest.bytes").tag("kind", "segment").summary().totalAmount()).isEqualTo(500);
    }

    @Test
    void rejectionsAndServerFailuresAreSeparate() {
        when(clips.commit(any(), any())).thenThrow(new ObjectStorageException("s3 down", new IOException("timeout")))
                .thenThrow(new IllegalStateException("bug"));

        upload(clip(1000), 999);                                                          // 바이트 수 불일치 → INVALID_ARGUMENT
        upload(clip(1000).toBuilder().setCameraId("cam-someone-else").build(), 1000);       // 남의 카메라 → PERMISSION_DENIED
        upload(segment(500).toBuilder().setRecordingRunId(CAMERA + "-bad").build(), 500);   // 조각 형식 → INVALID_ARGUMENT
        upload(clip(1000), 1000);                                                         // 일시 장애 → UNAVAILABLE
        upload(clip(1000), 1000);                                                         // 결정적 실패 → UNKNOWN

        assertThat(count("clip", "rejected")).isEqualTo(2);
        assertThat(count("segment", "rejected")).isEqualTo(1);
        assertThat(count("clip", "failed")).isEqualTo(2);
        assertThat(registry.find("spatialcam.ingest.bytes").summaries()).isEmpty();
    }

    @Test
    void aClientAbortIsCountedOnce() {
        Recorder response = new Recorder();
        ClipUploadObserver observer = new ClipUploadObserver(clips, segments, staging, 1 << 20, response, metrics);
        DeviceTestCredentials.runAs(CAMERA, () -> {
            observer.onNext(ClipChunk.newBuilder().setHeader(segment(500)).build());
            observer.onError(Status.CANCELLED.asRuntimeException());
            observer.onError(Status.CANCELLED.asRuntimeException());
        });
        assertThat(count("segment", "aborted")).isEqualTo(1);
        assertThat(registry.find("spatialcam.ingest").counters()).hasSize(1);
    }

    private void upload(ClipHeader header, int bytes) {
        Recorder response = new Recorder();
        ClipUploadObserver observer = new ClipUploadObserver(clips, segments, staging, 1 << 20, response, metrics);
        DeviceTestCredentials.runAs(CAMERA, () -> {
            observer.onNext(ClipChunk.newBuilder().setHeader(header).build());
            observer.onNext(ClipChunk.newBuilder().setData(ByteString.copyFrom(new byte[bytes])).build());
            observer.onCompleted();
        });
    }

    private double count(String kind, String result) {
        var c = registry.find("spatialcam.ingest").tag("kind", kind).tag("result", result).counter();
        return c == null ? 0 : c.count();
    }

    private static ClipHeader clip(long total) {
        return ClipHeader.newBuilder().setEventId(CAMERA + "-1762200000000-0").setCameraId(CAMERA)
                .setContentType("video/mp4").setTotalBytes(total).build();
    }

    private static ClipHeader segment(long total) {
        long t0 = 1_762_200_000_000L;
        return ClipHeader.newBuilder().setEventId(RUN + "-s0").setCameraId(CAMERA).setRecordingRunId(RUN)
                .setSegmentIndex(0).setSegmentEnd(SegmentEnd.SEGMENT_END_CONTINUES)
                .setStartWallMs(t0).setEndWallMs(t0 + 10_000).setEventWallMs(t0)
                .setContentType("video/mp2t").setTotalBytes(total).build();
    }

    private static final class Recorder implements StreamObserver<Ack> {
        @Override
        public void onNext(Ack value) {
        }

        @Override
        public void onError(Throwable t) {
        }

        @Override
        public void onCompleted() {
        }
    }
}
