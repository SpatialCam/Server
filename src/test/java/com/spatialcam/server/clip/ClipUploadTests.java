package com.spatialcam.server.clip;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import java.io.IOException;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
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
class ClipUploadTests {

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

    // ---------------------------------------------------------------- 정상 + 메타보다 먼저 도착

    @Test
    void clipIsStoredAsObjectAndRowEvenBeforeMetadata() throws Exception {
        String id = uniqueId();
        byte[] video = randomBytes(300_000);              // 64 KB 조각 5개
        byte[] keyframe = randomBytes(2_000);

        Ack ack = upload(header(id, video.length).setKeyframeJpeg(ByteString.copyFrom(keyframe)).build(),
                video, video.length);

        assertThat(ack.getAccepted()).isTrue();
        assertThat(objectBytes("clips/cam-test/" + id + ".mp4")).isEqualTo(video);
        assertThat(objectBytes("keyframes/cam-test/" + id + ".jpg")).isEqualTo(keyframe);
        assertThat(clipRows(id)).isEqualTo(1);
        assertThat(jdbc.sql("select size_bytes from clips where event_id = ?").param(id)
                .query(Long.class).single()).isEqualTo(video.length);
        // events 행 없이도 저장됨 (FK 없음) — 메타가 엣지 backlog 에 있는 동안 클립이 먼저 온 상황
        assertThat(jdbc.sql("select count(*) from events where event_id = ?").param(id)
                .query(Integer.class).single()).isZero();
        assertStagingEmpty();
    }

    // ---------------------------------------------------------------- 멱등

    @Test
    void retransmissionKeepsOneRowAndSameObject() throws Exception {
        String id = uniqueId();
        byte[] video = randomBytes(100_000);

        assertThat(upload(header(id, video.length).build(), video, video.length).getAccepted()).isTrue();
        assertThat(upload(header(id, video.length).build(), video, video.length).getAccepted()).isTrue();

        assertThat(clipRows(id)).isEqualTo(1);
        assertThat(objectBytes("clips/cam-test/" + id + ".mp4")).isEqualTo(video);
    }

    // ---------------------------------------------------------------- 클립 병합 (extra_event_ids → V17 연결)

    /** 합쳐진 이벤트가 연결로 저장된다 — 공백·대표 event_id·중복은 거부하지 않고 걸러 낸다. 재전송은 같은 결과(멱등). */
    @Test
    void extraEventIdsAreStoredAsLinksAndRetransmissionIsIdempotent() throws Exception {
        String id = uniqueId();
        String a = uniqueId();
        String b = uniqueId();
        byte[] video = randomBytes(70_000);
        ClipHeader h = header(id, video.length).addAllExtraEventIds(java.util.List.of(a, "", id, b, a)).build();

        assertThat(upload(h, video, video.length).getAccepted()).isTrue();
        assertThat(upload(h, video, video.length).getAccepted()).isTrue();

        assertThat(jdbc.sql("select event_id, camera_id from clip_event_links where clip_event_id = ? order by event_id")
                .param(id).query((rs, n) -> rs.getString(1) + "@" + rs.getString(2)).list())
                .containsExactlyInAnyOrder(a + "@cam-test", b + "@cam-test");
        assertThat(clipRows(id)).isEqualTo(1);
    }

    /** 엣지 제한(7)보다 훨씬 많은 연결은 엣지 결함 → INVALID_ARGUMENT, 아무것도 남기지 않는다. */
    @Test
    void tooManyExtraEventIdsAreRejected() throws IOException {
        String id = uniqueId();
        byte[] video = randomBytes(10_000);
        ClipHeader.Builder h = header(id, video.length);
        for (int i = 0; i <= ClipUploadObserver.MAX_EXTRA_EVENT_IDS; i++) {
            h.addExtraEventIds(uniqueId());
        }

        assertStatus(() -> upload(h.build(), video, video.length), Status.Code.INVALID_ARGUMENT);
        assertThat(clipRows(id)).isZero();
        assertStagingEmpty();
    }

    // ---------------------------------------------------------------- 불완전 스트림 → 아무것도 남기지 않음

    @Test
    void byteCountMismatchIsRejectedAndNothingIsStored() throws IOException {
        String id = uniqueId();
        byte[] video = randomBytes(200_000);

        // total_bytes 는 200 000 이라 해 놓고 150 000 만 보냄
        assertStatus(() -> upload(header(id, video.length).build(), video, 150_000),
                Status.Code.INVALID_ARGUMENT);

        assertThat(clipRows(id)).isZero();
        assertNoObject("clips/cam-test/" + id + ".mp4");
        assertStagingEmpty();
    }

    /** 헤더의 camera_id 가 인증된 기기와 다르면 PERMISSION_DENIED — 스테이징 파일도 만들지 않고 data 전에 끊는다. */
    @Test
    void headerForAnotherCameraIsPermissionDeniedAndNothingIsStored() throws IOException {
        String id = uniqueId();
        byte[] video = randomBytes(200_000);

        assertStatus(() -> upload(header(id, video.length).setCameraId("cam-someone-else").build(), video, video.length),
                Status.Code.PERMISSION_DENIED);

        assertThat(clipRows(id)).isZero();
        assertNoObject("clips/cam-test/" + id + ".mp4");
        assertStagingEmpty();
    }

    /**
     * 리뷰 후속: 한 채널(HTTP/2 연결 하나) 위에서 동시에 열린 클립 스트림은 call 마다 자기 자격 증명으로 판정된다 — 연결이나
     * 앞선 call 의 신원이 다른 call 에 새지 않는다. B 로 인증하고 A 의 camera_id 를 실은 스트림만 PERMISSION_DENIED.
     */
    @Test
    void concurrentStreamsOnOneChannelAreJudgedByTheirOwnCredentials() throws Exception {
        String camB = "cam-test-b";
        String secretB = "Y2FtLXRlc3QtYi1zZWNyZXQx";
        DeviceTestCredentials.provision(jdbc, passwordEncoder, camB, secretB);
        ManagedChannel shared = ManagedChannelBuilder.forAddress("127.0.0.1", GRPC_PORT).usePlaintext().build();
        try {
            EdgeEventServiceGrpc.EdgeEventServiceStub stub = EdgeEventServiceGrpc.newStub(shared);
            String idA = uniqueId();
            String idB = idFor(camB);
            String idX = uniqueId();
            byte[] video = randomBytes(300_000);
            Call a = openStream(stub.withInterceptors(DeviceTestCredentials.attach(DeviceTestCredentials.CAMERA,
                    DeviceTestCredentials.SECRET)));
            Call b = openStream(stub.withInterceptors(DeviceTestCredentials.attach(camB, secretB)));
            Call x = openStream(stub.withInterceptors(DeviceTestCredentials.attach(camB, secretB)));

            a.requests.onNext(ClipChunk.newBuilder().setHeader(header(idA, video.length)).build());
            b.requests.onNext(ClipChunk.newBuilder().setHeader(header(idB, video.length).setCameraId(camB)).build());
            x.requests.onNext(ClipChunk.newBuilder().setHeader(header(idX, video.length)).build());   // cam-test 를 사칭
            for (int off = 0; off < video.length; off += CHUNK) {                                       // 조각을 번갈아
                int n = Math.min(CHUNK, video.length - off);
                a.requests.onNext(ClipChunk.newBuilder().setData(ByteString.copyFrom(video, off, n)).build());
                b.requests.onNext(ClipChunk.newBuilder().setData(ByteString.copyFrom(video, off, n)).build());
                x.requests.onNext(ClipChunk.newBuilder().setData(ByteString.copyFrom(video, off, n)).build());
            }
            a.requests.onCompleted();
            b.requests.onCompleted();
            x.requests.onCompleted();

            assertThat(a.await().getAccepted()).isTrue();
            assertThat(b.await().getAccepted()).isTrue();
            assertStatus(x::await, Status.Code.PERMISSION_DENIED);
            assertThat(clipCamera(idA)).isEqualTo(DeviceTestCredentials.CAMERA);
            assertThat(clipCamera(idB)).isEqualTo(camB);
            assertThat(clipRows(idX)).isZero();
        } finally {
            shared.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
        }
    }

    private String clipCamera(String eventId) {
        return jdbc.sql("select camera_id from clips where event_id = ?").param(eventId).query(String.class).single();
    }

    @Test
    void dataBeforeHeaderIsRejected() {
        var call = openStream();
        call.requests.onNext(ClipChunk.newBuilder().setData(ByteString.copyFrom(randomBytes(10))).build());
        call.requests.onCompleted();

        assertStatus(call::await, Status.Code.INVALID_ARGUMENT);
    }

    @Test
    void clientCancelMidStreamLeavesNothing() throws Exception {
        String id = uniqueId();
        byte[] video = randomBytes(300_000);
        var call = openStream();
        call.requests.onNext(ClipChunk.newBuilder().setHeader(header(id, video.length)).build());
        call.requests.onNext(ClipChunk.newBuilder().setData(ByteString.copyFrom(video, 0, CHUNK)).build());

        call.requests.onError(new RuntimeException("edge shutting down"));   // 엣지 cancel() 과 같은 효과

        // 서버는 취소를 비동기로 받는다 → 스테이징 파일이 지워질 때까지 기다림
        await().atMost(Duration.ofSeconds(5)).untilAsserted(this::assertStagingEmpty);
        assertThat(clipRows(id)).isZero();
        assertNoObject("clips/cam-test/" + id + ".mp4");
    }

    // ---------------------------------------------------------------- 스토리지 장애 → UNAVAILABLE → 재전송 성공

    @Test
    void storageOutageReturnsUnavailableAndRetrySucceeds() throws Exception {
        String id = uniqueId();
        byte[] video = randomBytes(100_000);
        var docker = s3Container.getDockerClient();

        docker.pauseContainerCmd(s3Container.getContainerId()).exec();
        try {
            long t0 = System.nanoTime();
            assertStatus(() -> upload(header(id, video.length).build(), video, video.length),
                    Status.Code.UNAVAILABLE);
            assertThat(Duration.ofNanos(System.nanoTime() - t0)).isLessThan(Duration.ofSeconds(10));
        } finally {
            docker.unpauseContainerCmd(s3Container.getContainerId()).exec();
        }
        assertStagingEmpty();

        // 엣지 동작 재현: UNAVAILABLE 이면 처음부터 다시 보냄 (resume 없음)
        assertThat(uploadWithRetry(header(id, video.length).build(), video).getAccepted()).isTrue();
        assertThat(clipRows(id)).isEqualTo(1);
        assertThat(objectBytes("clips/cam-test/" + id + ".mp4")).isEqualTo(video);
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