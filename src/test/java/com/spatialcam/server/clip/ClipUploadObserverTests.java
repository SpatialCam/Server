package com.spatialcam.server.clip;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.dao.DataIntegrityViolationException;

import com.google.protobuf.ByteString;
import com.spatialcam.edge.event.v1.Ack;
import com.spatialcam.edge.event.v1.ClipChunk;
import com.spatialcam.edge.event.v1.ClipHeader;
import com.spatialcam.server.device.DeviceTestCredentials;
import com.spatialcam.server.storage.ObjectStorageException;

import io.grpc.Status;
import io.grpc.stub.StreamObserver;

/**
 * 커밋 실패의 상태 코드 — 엣지 분류의 짝. 엣지(15feb65)는 클립 경로의 INTERNAL 을 nginx RST(일시 장애)로 보고 재시도하므로
 * 서버의 결정적 실패는 INTERNAL 이 아니라 UNKNOWN(엣지 dead-letter)이어야 한다. 일시 장애는 UNAVAILABLE(엣지 보관).
 * 통합 테스트(ClipUploadTests)로는 결정적 커밋 실패를 만들기 어려워 수신기만 따로 본다.
 */
class ClipUploadObserverTests {

    @TempDir
    Path staging;

    @Test
    void deterministicCommitFailureIsUnknownNotInternal() throws IOException {
        Status status = uploadWithCommitFailure(new DataIntegrityViolationException("constraint"));

        assertThat(status.getCode()).isEqualTo(Status.Code.UNKNOWN);
        assertStagingEmpty();
    }

    @Test
    void unexpectedCommitBugIsUnknownNotInternal() throws IOException {
        Status status = uploadWithCommitFailure(new IllegalStateException("bug"));

        assertThat(status.getCode()).isEqualTo(Status.Code.UNKNOWN);
        assertStagingEmpty();
    }

    @Test
    void transientStorageFailureIsUnavailable() throws IOException {
        Status status = uploadWithCommitFailure(new ObjectStorageException("s3 down", new IOException("timeout")));

        assertThat(status.getCode()).isEqualTo(Status.Code.UNAVAILABLE);
        assertStagingEmpty();
    }

    private Status uploadWithCommitFailure(RuntimeException failure) {
        ClipIngest ingest = mock(ClipIngest.class);
        when(ingest.commit(any(), any())).thenThrow(failure);
        Recorder response = new Recorder();
        byte[] video = new byte[1000];
        ClipUploadObserver observer = new ClipUploadObserver(ingest, mock(SegmentIngest.class), staging, 1 << 20, response);

        // 콜백은 interceptor 가 붙인 기기 Context 안에서 불린다 — 같은 조건을 만든다
        DeviceTestCredentials.runAs(DeviceTestCredentials.CAMERA, () -> {
            observer.onNext(ClipChunk.newBuilder().setHeader(ClipHeader.newBuilder()
                    .setEventId("cam-test-commit-failure").setCameraId(DeviceTestCredentials.CAMERA)
                    .setContentType("video/mp4").setTotalBytes(video.length)).build());
            observer.onNext(ClipChunk.newBuilder().setData(ByteString.copyFrom(video)).build());
            observer.onCompleted();
        });

        assertThat(response.acks).isZero();
        assertThat(response.error).isNotNull();
        return Status.fromThrowable(response.error);
    }

    private void assertStagingEmpty() throws IOException {
        try (Stream<Path> files = Files.list(staging)) {
            assertThat(files).isEmpty();
        }
    }

    private static final class Recorder implements StreamObserver<Ack> {
        int acks;
        Throwable error;

        @Override
        public void onNext(Ack value) {
            acks++;
        }

        @Override
        public void onError(Throwable t) {
            error = t;
        }

        @Override
        public void onCompleted() {
        }
    }
}
