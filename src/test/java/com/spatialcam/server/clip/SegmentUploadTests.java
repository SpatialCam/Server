package com.spatialcam.server.clip;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import java.io.IOException;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.function.UnaryOperator;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;

import com.google.protobuf.ByteString;
import com.spatialcam.edge.event.v1.Ack;
import com.spatialcam.edge.event.v1.ClipChunk;
import com.spatialcam.edge.event.v1.ClipHeader;
import com.spatialcam.edge.event.v1.EdgeEventServiceGrpc;
import com.spatialcam.edge.event.v1.SegmentEnd;
import com.spatialcam.server.S3TestcontainersConfiguration;
import com.spatialcam.server.TestcontainersConfiguration;
import com.spatialcam.server.device.DeviceTestCredentials;
import com.spatialcam.server.storage.S3Properties;

import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import io.grpc.Status;
import io.grpc.stub.StreamObserver;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.NoSuchKeyException;

/**
 * StreamVideoClip 계약 통합 테스트 (HANDOFF_SERVER 8절 클립 항목 + proto ClipHeader 수신 측 계약).
 *
 * <p>엣지와 같은 경로: 실제 TCP gRPC + 실제 Postgres + 실제 S3 호환 스토리지.
 * 각 테스트는 고유 event_id 를 쓰므로 정리가 필요 없다.
 */
@SpringBootTest(properties = {
        // 스토리지 무응답 시나리오를 수 초 안에 끝내기 위해 (운영 8 s)
        "spatialcam.s3.timeout=3s"
})
@Import({TestcontainersConfiguration.class, S3TestcontainersConfiguration.class})
class SegmentUploadTests {

    private static final int CHUNK = 64 * 1024;   // 엣지 GrpcClipSender 와 같은 조각 크기
    private static final int GRPC_PORT = freePort();
    private static final Path STAGING =
            Path.of("build", "test-clip-staging", UUID.randomUUID().toString()).toAbsolutePath();

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        registry.add("spring.grpc.server.port", () -> GRPC_PORT);
        registry.add("spatialcam.clip.staging-dir", STAGING::toString);
    }

    @Autowired
    JdbcClient jdbc;

    @Autowired
    PasswordEncoder passwordEncoder;

    @Autowired
    S3Client s3;

    @Autowired
    S3Properties s3Props;

    @Autowired
    @Qualifier("s3Container")
    GenericContainer<?> s3Container;

    private ManagedChannel channel;

    @BeforeEach
    void openChannel() {
        // 엣지처럼 기기 자격 증명(x-camera-id / x-device-secret)을 모든 call 에 붙인다 — cam-test 를 출고해 둔다
        channel = DeviceTestCredentials.provisionedChannel(jdbc, passwordEncoder, GRPC_PORT);
    }

    @AfterEach
    void closeChannel() throws InterruptedException {
        channel.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
    }

    // ---------------------------------------------------------------- 연속 녹화 조각 (V21, Proto 85ac1eb ClipHeader 14–18)

    private static final long T0 = 1_762_200_000_000L;

    /** TS 조각: 이벤트 클립과 따로(clips 행 없음) 저장, 재전송은 같은 행을 덮어쓰고 적힌 체류를 바꾼다. */
    @Test
    void tsSegmentIsStoredApartFromClipsAndRetransmissionReplacesIt() throws Exception {
        String run = runId() + "-r1";
        byte[] data = randomBytes(5000);
        ClipHeader first = segment(run, 0, data.length).addEpisodeIds("cam-test-ep-a").build();

        assertThat(upload(first, data, data.length).getAccepted()).isTrue();
        assertThat(objectBytes("segments/cam-test/" + run + "/0.ts")).isEqualTo(data);
        Map<String, Object> row = jdbc.sql("select * from recording_segments where run_id = ?").param(run).query().singleRow();
        assertThat(row).containsEntry("camera_id", "cam-test").containsEntry("segment_index", 0)
                .containsEntry("start_wall_ms", T0).containsEntry("end_wall_ms", T0 + 10_000)
                .containsEntry("segment_end", 1).containsEntry("content_type", "video/mp2t")
                .containsEntry("init_size", 0).containsEntry("total_bytes", 5000L);
        assertThat(episodes(run, 0)).containsExactly("cam-test-ep-a");
        assertThat(clipRows(first.getEventId())).isZero();

        byte[] again = randomBytes(6000);
        ClipHeader retransmit = segment(run, 0, again.length).setSegmentEnd(SegmentEnd.SEGMENT_END_RUN_END)
                .addEpisodeIds("cam-test-ep-b").build();
        assertThat(upload(retransmit, again, again.length).getAccepted()).isTrue();
        assertThat(objectBytes("segments/cam-test/" + run + "/0.ts")).isEqualTo(again);
        assertThat(jdbc.sql("select count(*) from recording_segments where run_id = ?").param(run).query(Integer.class)
                .single()).isEqualTo(1);
        assertThat(jdbc.sql("select segment_end from recording_segments where run_id = ?").param(run)
                .query(Integer.class).single()).isEqualTo(2);
        assertThat(episodes(run, 0)).containsExactly("cam-test-ep-b");
        assertStagingEmpty();
    }

    /** 재시도로 순서가 바뀌어 와도 각각 저장. fMP4 는 .m4s 와 init 길이. */
    @Test
    void outOfOrderAndFragmentedMp4SegmentsAreStored() throws Exception {
        String run = runId() + "-r2";
        byte[] data = randomBytes(3000);
        upload(segment(run, 2, data.length).build(), data, data.length);
        upload(segment(run, 0, data.length).build(), data, data.length);
        assertThat(jdbc.sql("select segment_index from recording_segments where run_id = ? order by 1").param(run)
                .query(Integer.class).list()).containsExactly(0, 2);

        String mp4Run = runId() + "-r3";
        upload(segment(mp4Run, 0, data.length).setContentType("video/mp4").setSegmentInitSize(800).build(), data,
                data.length);
        assertThat(objectBytes("segments/cam-test/" + mp4Run + "/0.m4s")).isEqualTo(data);
        assertThat(jdbc.sql("select init_size from recording_segments where run_id = ?").param(mp4Run)
                .query(Integer.class).single()).isEqualTo(800);
    }

    /**
     * 사용자 결정 12-05(빈 곳 1 = 로그만): fMP4 배치가 segment_init_size 와 어긋나도 수신·저장은 그대로이고 WARN 한 줄만 남는다.
     * 맞는 조각(ftyp … moof)과 TS 조각에는 그 WARN 이 없다. 로그에는 box 이름만 — 파일 바이트는 나가지 않는다.
     */
    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void fmp4LayoutMismatchIsLoggedButStillStored(CapturedOutput output) throws Exception {
        byte[] zeros = new byte[3000];
        String bad = runId() + "-r7";
        upload(segment(bad, 4, zeros.length).setContentType("video/mp4").setSegmentInitSize(800).build(), zeros, zeros.length);
        assertThat(objectBytes("segments/cam-test/" + bad + "/4.m4s")).isEqualTo(zeros);
        assertThat(output.getOut()).contains("fMP4 segment layout mismatch (camera=cam-test, run=" + bad
                + ", index=4): expected ftyp at 0, got no box type — stored anyway");

        byte[] good = new byte[3000];
        box(good, 0, 24, "ftyp");
        box(good, 24, 800 - 24, "moov");
        box(good, 800, 3000 - 800, "moof");
        String fine = runId() + "-r8";
        upload(segment(fine, 0, good.length).setContentType("video/mp4").setSegmentInitSize(800).build(), good, good.length);
        String ts = runId() + "-r9";
        upload(segment(ts, 0, zeros.length).build(), zeros, zeros.length);
        assertThat(jdbc.sql("select count(*) from recording_segments where run_id in (?, ?)").params(fine, ts)
                .query(Integer.class).single()).isEqualTo(2);
        assertThat(output.getOut()).doesNotContain("run=" + fine + ",").doesNotContain("run=" + ts + ",");
    }

    private static void box(byte[] file, int at, int size, String type) {
        file[at] = (byte) (size >>> 24);
        file[at + 1] = (byte) (size >>> 16);
        file[at + 2] = (byte) (size >>> 8);
        file[at + 3] = (byte) size;
        byte[] t = type.getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        System.arraycopy(t, 0, file, at + 4, 4);
    }

    /** INVALID_ARGUMENT 목록(proto 주석) — 무엇도 저장되지 않는다. */
    @Test
    void malformedSegmentsAreInvalidArgument() throws Exception {
        byte[] data = randomBytes(1000);
        List<UnaryOperator<ClipHeader.Builder>> broken = List.of(
                b -> b.setSegmentIndex(-1).setEventId(b.getRecordingRunId() + "-s-1"),
                b -> b.setEventId(b.getRecordingRunId() + "-s9"),
                b -> b.setEndWallMs(b.getStartWallMs()),
                b -> b.setContentType("video/mp4").setSegmentInitSize(1000),
                b -> b.setSegmentInitSize(10),
                b -> b.setContentType("video/mp4").setSegmentInitSize(0));
        for (UnaryOperator<ClipHeader.Builder> breakIt : broken) {
            String run = runId() + "-r1";
            ClipHeader h = breakIt.apply(segment(run, 0, data.length)).build();
            assertStatus(() -> upload(h, data, data.length), Status.Code.INVALID_ARGUMENT);
            assertThat(segmentRows(run)).isZero();
        }
        assertStagingEmpty();
    }

    /**
     * 검토 후속(281877a): run_id 형식·길이·문자, episode_id 길이, uint32 init(2^31 이상), end < start, 모르는 끝 값(99 → CONTINUES),
     * 빈·중복 episode(걸러서 수용).
     */
    @Test
    void runIdFormatAndUnsignedInitAreChecked() throws Exception {
        byte[] data = randomBytes(1000);
        String good = runId();
        List<String> badRuns = List.of("cam-test-12-x3", "cam-test-12-r", "cam-test-12-r3/../x", "cam-test-1é-r3",
                "cam-test-" + "1".repeat(120) + "-r1");
        for (String run : badRuns) {
            ClipHeader h = segment(run, 0, data.length).build();
            assertStatus(() -> upload(h, data, data.length), Status.Code.INVALID_ARGUMENT);
            assertThat(segmentRows(run)).isZero();
        }
        ClipHeader longEpisode = segment(good + "-r1", 0, data.length).addEpisodeIds("cam-test-" + "e".repeat(130)).build();
        assertStatus(() -> upload(longEpisode, data, data.length), Status.Code.INVALID_ARGUMENT);
        ClipHeader hugeInit = segment(good + "-r2", 0, data.length).setContentType("video/mp4").setSegmentInitSize(0x80000000)
                .build();
        assertStatus(() -> upload(hugeInit, data, data.length), Status.Code.INVALID_ARGUMENT);
        ClipHeader backwards = segment(good + "-r3", 0, data.length).setEndWallMs(T0 - 1).build();
        assertStatus(() -> upload(backwards, data, data.length), Status.Code.INVALID_ARGUMENT);

        String run = good + "-r4";
        ClipHeader odd = segment(run, 0, data.length).setSegmentEndValue(99)
                .addEpisodeIds("").addEpisodeIds("cam-test-ep-1").addEpisodeIds("cam-test-ep-1").build();
        assertThat(upload(odd, data, data.length).getAccepted()).isTrue();
        assertThat(jdbc.sql("select segment_end from recording_segments where run_id = ?").param(run)
                .query(Integer.class).single()).isEqualTo(1);
        assertThat(episodes(run, 0)).containsExactly("cam-test-ep-1");
        assertStagingEmpty();
    }

    /** run_id·episode_ids 도 "<인증 camera_id>-" 접두어 — 아니면 PERMISSION_DENIED, 저장 없음. */
    @Test
    void foreignRunOrEpisodeIdsArePermissionDenied() throws Exception {
        byte[] data = randomBytes(1000);
        String foreignRun = idFor("cam-other") + "-r1";
        ClipHeader foreign = segment(foreignRun, 0, data.length).setEventId(uniqueId() + "-s0").build();
        assertStatus(() -> upload(foreign, data, data.length), Status.Code.PERMISSION_DENIED);

        String run = runId() + "-r1";
        ClipHeader foreignEpisode = segment(run, 0, data.length).addEpisodeIds("cam-test-ep").addEpisodeIds("cam-other-ep")
                .build();
        assertStatus(() -> upload(foreignEpisode, data, data.length), Status.Code.PERMISSION_DENIED);
        assertThat(segmentRows(run)).isZero();
        assertThat(segmentRows(foreignRun)).isZero();

        // 17 번째 이후(버려질 자리)라도 남의 것이면 거부 — 위조 신호(접두어 검사는 전부 본다)
        ClipHeader.Builder many = segment(run, 0, data.length);
        for (int i = 0; i < 16; i++) {
            many.addEpisodeIds("cam-test-ep-" + i);
        }
        ClipHeader late = many.addEpisodeIds("cam-other-ep").build();
        assertStatus(() -> upload(late, data, data.length), Status.Code.PERMISSION_DENIED);
        assertThat(segmentRows(run)).isZero();
        assertStagingEmpty();
    }

    /**
     * 버리고 수용: 16개 넘는 체류, 조각의 keyframe·extra_event_ids(남의 것이어도 보지 않는다), UNSPECIFIED 끝(→ CONTINUES),
     * 모르는 content_type(.bin 으로 저장). recording_run_id 가 빈 클립의 15–18 번은 버리고 이벤트 클립으로 저장.
     */
    @Test
    void ignoredFieldsAreDroppedAndTheSegmentAccepted() throws Exception {
        byte[] data = randomBytes(2000);
        String run = runId() + "-r1";
        ClipHeader.Builder b = segment(run, 0, data.length).setSegmentEnd(SegmentEnd.SEGMENT_END_UNSPECIFIED)
                .setContentType("video/x-future").setKeyframeJpeg(ByteString.copyFrom(new byte[] {1, 2}))
                .addExtraEventIds("cam-other-elsewhere");
        for (int i = 0; i < 20; i++) {
            b.addEpisodeIds("cam-test-ep-" + i);
        }
        assertThat(upload(b.build(), data, data.length).getAccepted()).isTrue();
        assertThat(episodes(run, 0)).hasSize(16).contains("cam-test-ep-0", "cam-test-ep-15").doesNotContain("cam-test-ep-16");
        assertThat(jdbc.sql("select segment_end from recording_segments where run_id = ?").param(run)
                .query(Integer.class).single()).isEqualTo(1);
        assertThat(objectBytes("segments/cam-test/" + run + "/0.bin")).isEqualTo(data);
        assertNoObject("keyframes/cam-test/" + run + "-s0.jpg");
        assertThat(jdbc.sql("select count(*) from clip_event_links where clip_event_id = ?").param(run + "-s0")
                .query(Integer.class).single()).isZero();

        String clipId = uniqueId();
        ClipHeader clip = header(clipId, data.length).setSegmentIndex(3).addEpisodeIds("cam-test-ep-x")
                .setSegmentInitSize(5).build();
        assertThat(upload(clip, data, data.length).getAccepted()).isTrue();
        assertThat(clipRows(clipId)).isEqualTo(1);
        assertThat(jdbc.sql("select count(*) from segment_episodes where episode_id = 'cam-test-ep-x'")
                .query(Integer.class).single()).isZero();
    }

    /** 엣지 형식 run 접두어 "cam-test-<process_start_ms>" (뒤에 "-r<seq>" 를 붙인다). */
    private static String runId() {
        return "cam-test-" + (1_000_000_000_000L + new Random().nextInt(Integer.MAX_VALUE));
    }

    private static ClipHeader.Builder segment(String run, int index, long totalBytes) {
        return ClipHeader.newBuilder()
                .setEventId(run + "-s" + index)
                .setCameraId("cam-test")
                .setRecordingRunId(run)
                .setSegmentIndex(index)
                .setSegmentEnd(SegmentEnd.SEGMENT_END_CONTINUES)
                .setStartWallMs(T0 + index * 10_000L)
                .setEndWallMs(T0 + (index + 1) * 10_000L)
                .setEventWallMs(T0 + index * 10_000L)
                .setContentType("video/mp2t")
                .setTotalBytes(totalBytes);
    }

    private List<String> episodes(String run, int index) {
        return jdbc.sql("select episode_id from segment_episodes where run_id = ? and segment_index = ? order by episode_id")
                .params(run, index).query(String.class).list();
    }

    private int segmentRows(String run) {
        return jdbc.sql("select count(*) from recording_segments where run_id = ?").param(run).query(Integer.class)
                .single();
    }

    // ---------------------------------------------------------------- helpers

    /** header 1개 + data 조각(sendBytes 만큼) + onCompleted. 응답 ack 또는 실패 Status. */
    private Ack upload(ClipHeader header, byte[] data, int sendBytes) throws Exception {
        var call = openStream();
        call.requests.onNext(ClipChunk.newBuilder().setHeader(header).build());
        for (int off = 0; off < sendBytes; off += CHUNK) {
            int n = Math.min(CHUNK, sendBytes - off);
            call.requests.onNext(ClipChunk.newBuilder().setData(ByteString.copyFrom(data, off, n)).build());
        }
        call.requests.onCompleted();
        return call.await();
    }

    private Ack uploadWithRetry(ClipHeader header, byte[] data) throws Exception {
        for (int attempt = 0; ; attempt++) {
            try {
                return upload(header, data, data.length);
            } catch (ExecutionException e) {
                if (attempt >= 9 || Status.fromThrowable(e.getCause()).getCode() != Status.Code.UNAVAILABLE) {
                    throw e;
                }
                Thread.sleep(500);
            }
        }
    }

    private Call openStream() {
        return openStream(EdgeEventServiceGrpc.newStub(channel));
    }

    private Call openStream(EdgeEventServiceGrpc.EdgeEventServiceStub stub) {
        var result = new CompletableFuture<Ack>();
        StreamObserver<ClipChunk> requests = stub
                .withDeadlineAfter(30, TimeUnit.SECONDS)
                .streamVideoClip(new StreamObserver<>() {
                    private Ack ack;

                    @Override
                    public void onNext(Ack value) {
                        ack = value;
                    }

                    @Override
                    public void onError(Throwable t) {
                        result.completeExceptionally(t);
                    }

                    @Override
                    public void onCompleted() {
                        result.complete(ack);
                    }
                });
        return new Call(requests, result);
    }

    private record Call(StreamObserver<ClipChunk> requests, CompletableFuture<Ack> result) {
        Ack await() throws Exception {
            return result.get(30, TimeUnit.SECONDS);
        }
    }

    @FunctionalInterface
    private interface ThrowingCall {
        Object run() throws Exception;
    }

    private static void assertStatus(ThrowingCall call, Status.Code expected) {
        assertThatThrownBy(call::run)
                .isInstanceOf(ExecutionException.class)
                .satisfies(e -> assertThat(Status.fromThrowable(e.getCause()).getCode()).isEqualTo(expected));
    }

    private static ClipHeader.Builder header(String eventId, long totalBytes) {
        return ClipHeader.newBuilder()
                .setEventId(eventId)
                .setCameraId("cam-test")
                .setStartWallMs(1_762_199_992_000L)
                .setEndWallMs(1_762_200_002_000L)
                .setEventWallMs(1_762_200_000_000L)
                .setContentType("video/mp4")
                .setWidth(640).setHeight(360).setFps(15)
                .setTotalBytes(totalBytes);
    }

    private byte[] objectBytes(String key) {
        return s3.getObjectAsBytes(b -> b.bucket(s3Props.bucket()).key(key)).asByteArray();
    }

    private void assertNoObject(String key) {
        assertThatThrownBy(() -> s3.headObject(b -> b.bucket(s3Props.bucket()).key(key)))
                .isInstanceOf(NoSuchKeyException.class);
    }

    private int clipRows(String eventId) {
        return jdbc.sql("select count(*) from clips where event_id = ?").param(eventId)
                .query(Integer.class).single();
    }

    private void assertStagingEmpty() throws IOException {
        try (Stream<Path> files = Files.list(STAGING)) {
            assertThat(files).isEmpty();
        }
    }

    private static byte[] randomBytes(int n) {
        byte[] b = new byte[n];
        new Random(n).nextBytes(b);
        return b;
    }

    /** 엣지 형식 "<camera_id>-…" — 서버가 접두어를 검사한다(DeviceContext.checkEventId). */
    private static String uniqueId() {
        return idFor("cam-test");
    }

    private static String idFor(String cameraId) {
        return cameraId + "-" + UUID.randomUUID();
    }

    private static int freePort() {
        try (ServerSocket s = new ServerSocket(0)) {
            return s.getLocalPort();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }
}