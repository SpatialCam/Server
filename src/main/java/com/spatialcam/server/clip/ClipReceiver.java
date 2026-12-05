package com.spatialcam.server.clip;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.stream.Stream;

import org.springframework.stereotype.Component;

import com.spatialcam.edge.event.v1.Ack;
import com.spatialcam.edge.event.v1.ClipChunk;

import io.grpc.stub.StreamObserver;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * StreamVideoClip 스트림마다 수신기({@link ClipUploadObserver})를 하나씩 만든다.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ClipReceiver {

    private final ClipIngest ingest;
    private final SegmentIngest segments;
    private final ClipProperties props;
    private final com.spatialcam.server.metrics.AppMetrics metrics;

    /**
     * 스테이징 디렉터리 준비. 이전 프로세스가 수신 도중 죽어 남긴 조각 파일은 지운다
     * (불완전한 클립 — 엣지가 처음부터 다시 보낸다). 서버 인스턴스 1개 전제.
     */
    @PostConstruct
    void prepareStaging() throws IOException {
        Files.createDirectories(props.stagingDir());
        try (Stream<Path> leftovers = Files.list(props.stagingDir())) {
            leftovers.filter(p -> p.getFileName().toString().startsWith(ClipUploadObserver.STAGING_PREFIX))
                    .forEach(ClipReceiver::deleteQuietly);
        }
        log.info("clip staging dir: {} (max clip {})", props.stagingDir(), props.maxSize());
    }

    public StreamObserver<ClipChunk> open(StreamObserver<Ack> response) {
        return new ClipUploadObserver(ingest, segments, props.stagingDir(), props.maxSize().toBytes(), response,
                metrics);
    }

    private static void deleteQuietly(Path p) {
        try {
            Files.deleteIfExists(p);
            log.info("removed leftover staging file {}", p.getFileName());
        } catch (IOException e) {
            log.warn("could not remove leftover staging file {}: {}", p, e.getMessage());
        }
    }
}