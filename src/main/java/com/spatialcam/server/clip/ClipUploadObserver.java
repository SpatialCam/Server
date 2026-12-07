package com.spatialcam.server.clip;

import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;

import com.google.protobuf.ByteString;
import com.spatialcam.edge.event.v1.Ack;
import com.spatialcam.edge.event.v1.ClipChunk;
import com.spatialcam.edge.event.v1.ClipHeader;
import com.spatialcam.server.device.DeviceContext;
import com.spatialcam.server.device.DeviceContext.AuthenticatedDevice;
import com.spatialcam.server.grpc.StorageFailures;
import com.spatialcam.server.metrics.AppMetrics;
import com.spatialcam.server.metrics.AppMetrics.IngestKind;
import com.spatialcam.server.metrics.AppMetrics.IngestResult;

import io.grpc.Status;
import io.grpc.stub.StreamObserver;
import lombok.extern.slf4j.Slf4j;

/**
 * 클립 스트림 1개의 수신 상태 기계. 첫 메시지 = header, 이후 data 조각.
 *
 * <pre>
 *   [대기] --header--> [수신 중] --data*--> [수신 중] --onCompleted--> 검증 → 커밋 → ack
 *      \--data--> 거부        \--header--> 거부        \--onError(취소/끊김)--> 정리만
 *      \--header(camera_id ≠ 인증된 기기)--> PERMISSION_DENIED (스테이징 파일 없음)
 * </pre>
 *
 * <p>받는 대로 디스크(스테이징 파일)에 쓰고, 스트림이 끝나 바이트 수가 맞을 때만 오브젝트
 * 스토리지에 올린다. 메모리 사용은 클립 크기와 무관하게 일정하고, 불완전한 스트림이
 * 오브젝트를 만들 경로가 아예 없다(multipart abort 처리 불필요).
 *
 * <p>gRPC 는 한 스트림의 콜백(onNext/onError/onCompleted)을 순차 호출하므로 동기화가 필요 없다.
 */
@Slf4j
final class ClipUploadObserver implements StreamObserver<ClipChunk> {

    static final String STAGING_PREFIX = "clip-";

    /** 헤더의 extra_event_ids 상한 — 엣지 제한(7, proto 계약)보다 넉넉히. 넘으면 INVALID_ARGUMENT. */
    static final int MAX_EXTRA_EVENT_IDS = 16;

    private static final Ack ACCEPTED = Ack.newBuilder().setAccepted(true).build();

    private final ClipIngest ingest;
    private final SegmentIngest segments;
    private final Path stagingDir;
    private final long maxBytes;
    private final StreamObserver<Ack> response;
    private final AppMetrics metrics;
    /** 지표용 종류 — 헤더가 오면 정해진다(헤더 전 거부는 CLIP 으로 센다). */
    private IngestKind kind = IngestKind.CLIP;

    private ClipHeader header;
    private Path staged;
    private OutputStream out;
    private long received;
    private boolean done;   // 응답을 이미 보냈거나 클라이언트가 끊음 → 이후 콜백 무시

    ClipUploadObserver(ClipIngest ingest, SegmentIngest segments, Path stagingDir, long maxBytes,
                       StreamObserver<Ack> response) {
        this(ingest, segments, stagingDir, maxBytes, response, AppMetrics.NOOP);
    }

    ClipUploadObserver(ClipIngest ingest, SegmentIngest segments, Path stagingDir, long maxBytes,
                       StreamObserver<Ack> response, AppMetrics metrics) {
        this.ingest = ingest;
        this.segments = segments;
        this.stagingDir = stagingDir;
        this.maxBytes = maxBytes;
        this.response = response;
        this.metrics = metrics;
    }

    @Override
    public void onNext(ClipChunk chunk) {
        if (done) {
            return;
        }
        try {
            switch (chunk.getPartCase()) {
                case HEADER -> onHeader(chunk.getHeader());
                case DATA -> onData(chunk.getData());
                // 엣지가 새 part 종류를 먼저 추가한 경우: 무시 (data 바이트 수 검증에는 영향 없음)
                case PART_NOT_SET -> log.debug("ignoring unknown clip chunk part (event_id={})", eventId());
            }
        } catch (IOException e) {
            // 스테이징 디스크 쓰기 실패(디스크 가득 등) = 클립 문제가 아니라 서버 자원 문제 → 엣지 재시도
            log.warn("clip staging write failed (event_id={}): {}", eventId(), e.getMessage());
            fail(Status.UNAVAILABLE.withDescription("clip staging failed").withCause(e));
        }
    }

    private void onHeader(ClipHeader h) throws IOException {
        if (header != null) {
            reject("header sent twice");
            return;
        }
        kind = SegmentIngest.isSegment(h) ? IngestKind.SEGMENT : IngestKind.CLIP;
        if (h.getEventId().isBlank()) {
            reject("event_id is empty");
            return;
        }
        // 헤더 camera_id = 인증된 기기여야 한다 — 스테이징 파일을 만들기 전, data 를 하나도 받기 전에 끊는다.
        // (콜백은 interceptor 가 붙인 gRPC Context 안에서 불린다)
        // event_id·extra_event_ids 도 "<인증된 camera_id>-" 접두어여야 한다(DeviceContext.checkEventId). extra 가 하나라도 남의 것이면
        // 클립 전체를 거부한다 — 정상 엣지는 만들 수 없는 헤더(모든 id 가 같은 cfg.camera_id 접두어)라 기기 결함·위조 신호이고,
        // 공백·중복처럼 무해한 결함을 걸러 내는 것(ClipIngest.extraEventIds)과 다르다. 본문 camera_id 불일치와 같은 분류.
        // 조각(recording_run_id): run_id·episode_ids 도 같은 접두어 계약(Proto 85ac1eb). 조각의 extra_event_ids 는 버리므로 보지 않는다.
        boolean segment = SegmentIngest.isSegment(h);
        Optional<Status> denied = DeviceContext.checkCamera(h.getCameraId())
                .or(() -> DeviceContext.checkEventId(h.getEventId()))
                .or(() -> segment
                        ? DeviceContext.checkEventId(h.getRecordingRunId())
                                .or(() -> firstForeign(h.getEpisodeIdsList()))
                        : firstForeign(h.getExtraEventIdsList()));
        if (denied.isPresent()) {
            log.warn("rejected clip (event_id={}): {} (authenticated camera='{}')", h.getEventId(),
                    denied.get().getCode(), DeviceContext.current().map(AuthenticatedDevice::cameraId).orElse("-"));
            fail(denied.get());
            return;
        }
        if (segment) {
            Optional<String> invalid = SegmentIngest.invalid(h);
            if (invalid.isPresent()) {
                reject(invalid.get());
                return;
            }
        } else if (h.getExtraEventIdsCount() > MAX_EXTRA_EVENT_IDS) {
            // 엣지 제한은 7개(proto 계약). 이보다 훨씬 많으면 엣지 결함 — 재전송해도 같다
            reject("extra_event_ids has " + h.getExtraEventIdsCount() + " entries, limit " + MAX_EXTRA_EVENT_IDS);
            return;
        }
        if (h.getTotalBytes() <= 0) {
            reject("total_bytes must be > 0, got " + h.getTotalBytes());
            return;
        }
        if (h.getTotalBytes() > maxBytes) {
            reject("total_bytes " + h.getTotalBytes() + " exceeds limit " + maxBytes);
            return;
        }
        header = h;
        staged = Files.createTempFile(stagingDir, STAGING_PREFIX, ".part");
        out = new BufferedOutputStream(Files.newOutputStream(staged));
    }

    private void onData(ByteString data) throws IOException {
        if (header == null) {
            reject("data before header");
            return;
        }
        received += data.size();
        if (received > header.getTotalBytes()) {
            // 끝까지 기다리지 않고 바로 끊는다 — 상한을 속인 스트림이 디스크를 채우지 못하게
            reject("received " + received + " bytes, more than total_bytes " + header.getTotalBytes());
            return;
        }
        data.writeTo(out);
    }

    /** 클라이언트 취소 / deadline 초과 / 연결 끊김. 응답할 상대가 없으니 정리만 한다. */
    @Override
    public void onError(Throwable t) {
        if (!done) {
            metrics.ingest(kind, IngestResult.ABORTED);
            log.info("clip stream aborted by client (event_id={}, {}/{} bytes): {}",
                    eventId(), received, header == null ? "?" : header.getTotalBytes(),
                    Status.fromThrowable(t).getCode());
        }
        done = true;
        cleanup();
    }

    @Override
    public void onCompleted() {
        if (done) {
            return;
        }
        if (header == null) {
            reject("stream ended without header");
            return;
        }
        try {
            out.close();   // 버퍼를 디스크로 — 이후 업로드가 파일 전체를 읽는다
            out = null;
        } catch (IOException e) {
            fail(Status.UNAVAILABLE.withDescription("clip staging failed").withCause(e));
            return;
        }
        if (received != header.getTotalBytes()) {
            reject("received " + received + " bytes, total_bytes says " + header.getTotalBytes());
            return;
        }

        try {
            // 오브젝트 → 행 (반환 = 커밋 완료). 조각은 연속 녹화(V21)
            ClipStore.Saved saved = SegmentIngest.isSegment(header)
                    ? (segments.commit(header, staged) ? ClipStore.Saved.FIRST : ClipStore.Saved.AGAIN)
                    : ingest.store(header, staged);
            boolean first = saved == ClipStore.Saved.FIRST;
            if (SegmentIngest.isSegment(header)) {   // 10 s 마다 오므로 DEBUG(검토 nit)
                log.debug("{} segment {} camera={} {} bytes {}", first ? "stored" : "replaced (retransmit)",
                        header.getEventId(), header.getCameraId(), received, header.getContentType());
            } else {
                // 지운 이벤트의 클립은 저장하지 않았다 — 재전송과 구분해 남긴다(삭제 뒤 재전송을 볼 수 있게)
                log.info("{} clip event_id={} camera={} {} bytes {}",
                        first ? "stored" : saved == ClipStore.Saved.DELETED ? "skipped (deleted event)"
                                : "replaced (retransmit)", header.getEventId(),
                        header.getCameraId(), received, header.getContentType());
            }
            done = true;
            metrics.ingest(kind, first ? IngestResult.STORED
                    : saved == ClipStore.Saved.DELETED ? IngestResult.DELETED : IngestResult.DUPLICATE);
            metrics.ingestBytes(kind, received);
            response.onNext(ACCEPTED);
            response.onCompleted();
        } catch (ClipOwnershipConflict e) {
            // 남의 event_id — 재전송해도 같다. 본문 camera_id 불일치와 같은 분류(엣지는 그 클립만 dead-letter)
            log.warn("rejected clip (event_id={}): {}", header.getEventId(), e.getMessage());
            fail(Status.PERMISSION_DENIED.withDescription("event_id belongs to another camera"));
        } catch (RuntimeException e) {
            // 스트림 콜백 안에서 직접 응답한다(예외를 던져 전역 핸들러에 맡기지 않음) → 같은 분류를 여기서 적용
            if (StorageFailures.isTransient(e)) {
                log.warn("clip commit failed transiently (event_id={}) -> UNAVAILABLE: {}",
                        header.getEventId(), e.getMessage());
                fail(Status.UNAVAILABLE.withDescription("storage temporarily unavailable").withCause(e));
            } else {
                // 재전송해도 같은 결과(서버 결함·데이터 문제) → UNKNOWN: 엣지가 그 클립만 dead-letter 하고 다음으로 진행한다.
                // INTERNAL 을 쓰지 않는다 — 엣지는 클립 경로의 INTERNAL 을 nginx 가 스트림을 RST 로 끊은 경우(일시 장애)로
                // 보고 재시도하므로(엣지 15feb65), 결정적 실패가 큐 맨 앞에서 영원히 재시도된다. 이 서버는 INTERNAL 을 내지 않는다.
                log.error("clip commit failed (event_id={})", header.getEventId(), e);
                fail(Status.UNKNOWN.withDescription("clip commit failed").withCause(e));
            }
        } finally {
            cleanup();
        }
    }

    /** 공백이 아닌 id 중 "<인증된 camera_id>-" 접두어가 아닌 첫 것의 거부 상태. */
    private static Optional<Status> firstForeign(java.util.List<String> ids) {
        return ids.stream().filter(id -> !id.isBlank()).map(DeviceContext::checkEventId).flatMap(Optional::stream)
                .findFirst();
    }

    /** 재전송해도 고쳐지지 않는 결함 → INVALID_ARGUMENT (엣지 dead-letter). */
    private void reject(String why) {
        log.warn("rejected clip (event_id={}): {}", eventId(), why);
        fail(Status.INVALID_ARGUMENT.withDescription(why));
    }

    private void fail(Status status) {
        // 형식·권한·인증 거부(엣지 dead-letter)와 서버 쪽 실패(UNAVAILABLE 재시도·UNKNOWN)를 나눠 센다 — 이벤트 수신과 같은 정의
        Status.Code code = status.getCode();
        metrics.ingest(kind, code == Status.Code.INVALID_ARGUMENT || code == Status.Code.PERMISSION_DENIED
                || code == Status.Code.UNAUTHENTICATED ? IngestResult.REJECTED : IngestResult.FAILED);
        done = true;
        cleanup();
        response.onError(status.asRuntimeException());
    }

    /** 몇 번 불려도 안전. 스테이징 파일은 성공·실패·취소 모든 경로에서 지워진다. */
    private void cleanup() {
        if (out != null) {
            try {
                out.close();
            } catch (IOException ignored) {
                // 지울 파일이므로 무시
            }
            out = null;
        }
        if (staged != null) {
            try {
                Files.deleteIfExists(staged);
            } catch (IOException e) {
                log.warn("could not delete staging file {}: {}", staged, e.getMessage());
            }
            staged = null;
        }
    }

    private String eventId() {
        return header == null ? "?" : header.getEventId();
    }
}