package com.spatialcam.server.event;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.net.ServerSocket;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import com.google.protobuf.ByteString;
import com.spatialcam.edge.event.v1.Ack;
import com.spatialcam.edge.event.v1.ClipChunk;
import com.spatialcam.edge.event.v1.ClipHeader;
import com.spatialcam.edge.event.v1.EdgeEventServiceGrpc;
import com.spatialcam.edge.event.v1.EventDTO;
import com.spatialcam.edge.event.v1.EventType;
import com.spatialcam.edge.event.v1.FallData;
import com.spatialcam.edge.event.v1.UnknownData;
import com.spatialcam.server.S3TestcontainersConfiguration;
import com.spatialcam.server.TestcontainersConfiguration;
import com.spatialcam.server.device.DeviceTestCredentials;
import com.spatialcam.server.search.EventIndexStore;
import com.spatialcam.server.storage.S3Properties;

import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.stub.StreamObserver;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.NoSuchKeyException;

/**
 * 사용자 격리(12-03): event_id 는 엣지가 정하는 문자열이라, 카메라 B 의 기기가 카메라 A(다른 주인)의 event_id 를 써서
 * <ul>
 *   <li>A 의 클립 행·오브젝트를 덮어쓰거나,</li>
 *   <li>A 의 이벤트에 자기 영상을 붙이거나,</li>
 *   <li>A 의 이벤트 id 로 감지(UnknownDetected)를 넣어 A 의 events.raw 를 읽히고 고치게 하거나,</li>
 * </ul>
 * 피드·검색 인덱싱·후보 프레임에 남의 것이 보이게 할 수 없어야 한다. 실제 gRPC(기기 인증) + Postgres + S3 호환 스토리지.
 */
@SpringBootTest
@Import({TestcontainersConfiguration.class, S3TestcontainersConfiguration.class})
class CrossCameraIsolationTests {

    private static final int GRPC_PORT = freePort();
    private static final Path STAGING =
            Path.of("build", "test-clip-staging", UUID.randomUUID().toString()).toAbsolutePath();
    private static final String SECRET_A = "Y3Jvc3MtY2FtZXJhLWEtc2Vj";
    private static final String SECRET_B = "Y3Jvc3MtY2FtZXJhLWItc2Vj";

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
    EventFeedStore feed;

    @Autowired
    EventIndexStore index;

    private ManagedChannel channelA;
    private ManagedChannel channelB;
    private String cameraA;
    private String cameraB;
    private long ownerA;
    private long ownerB;

    @BeforeEach
    void setUp() {
        cameraA = "cam-iso-a-" + UUID.randomUUID().toString().substring(0, 8);
        cameraB = "cam-iso-b-" + UUID.randomUUID().toString().substring(0, 8);
        channelA = channel(cameraA, SECRET_A);
        channelB = channel(cameraB, SECRET_B);
        ownerA = newOwner(cameraA);
        ownerB = newOwner(cameraB);
    }

    @AfterEach
    void tearDown() throws InterruptedException {
        channelA.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
        channelB.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
    }

    /** A 의 이벤트·클립이 있는데 B 가 같은 id 로 클립 → PERMISSION_DENIED, A 의 행·오브젝트 그대로, B 의 오브젝트 없음. */
    @Test
    void anotherCameraCannotOverwriteAClip() throws Exception {
        String id = uniqueId();
        byte[] videoA = bytes(80_000, 1);
        byte[] keyA = bytes(1_000, 2);
        assertThat(send(channelA, fall(id, cameraA)).getAccepted()).isTrue();
        assertThat(upload(channelA, header(id, cameraA, videoA.length).setKeyframeJpeg(ByteString.copyFrom(keyA)).build(),
                videoA).getAccepted()).isTrue();

        byte[] videoB = bytes(80_000, 3);
        assertDenied(() -> upload(channelB, header(id, cameraB, videoB.length)
                .setKeyframeJpeg(ByteString.copyFrom(bytes(1_000, 4))).build(), videoB));

        assertThat(clipRow(id)).containsEntry("camera_id", cameraA)
                .containsEntry("object_key", "clips/" + cameraA + "/" + id + ".mp4");
        assertThat(object("clips/" + cameraA + "/" + id + ".mp4")).isEqualTo(videoA);
        assertThat(object("keyframes/" + cameraA + "/" + id + ".jpg")).isEqualTo(keyA);
        assertNoObject("clips/" + cameraB + "/" + id + ".mp4");
    }

    /** A 의 이벤트(클립 아직 없음)에 B 가 클립 → 거부. 행이 생기지 않고 A 의 피드에 클립이 없다. */
    @Test
    void anotherCameraCannotAttachVideoToMyEvent() throws Exception {
        String id = uniqueId();
        assertThat(send(channelA, fall(id, cameraA)).getAccepted()).isTrue();

        byte[] video = bytes(50_000, 5);
        assertDenied(() -> upload(channelB, header(id, cameraB, video.length).build(), video));

        assertThat(jdbc.sql("select count(*) from clips where event_id = ?").param(id).query(Integer.class).single())
                .isZero();
        assertThat(feed.byIds(ownerA, List.of(id))).singleElement()
                .satisfies(r -> assertThat(r.clipKey()).isNull());
    }

    /**
     * B 가 A 의 (아직 안 온) 이벤트 id 로 클립을 먼저 올리려 해도 접두어 검사가 거부한다(사용자 결정 (A)) → A 의 이벤트·클립은 정상.
     * 7b938cc 의 남은 한계(먼저 올린 클립 때문에 A 의 진짜 클립이 거부됨)가 닫혔다.
     */
    @Test
    void aClipForMyFutureEventIdIsRefusedSoMyRealClipStillArrives() throws Exception {
        String id = uniqueId();
        byte[] video = bytes(50_000, 6);
        assertDenied(() -> upload(channelB, header(id, cameraB, video.length).build(), video));

        assertThat(send(channelA, fall(id, cameraA)).getAccepted()).isTrue();
        byte[] real = bytes(50_000, 8);
        assertThat(upload(channelA, header(id, cameraA, real.length).build(), real).getAccepted()).isTrue();
        assertThat(feed.byIds(ownerA, List.of(id))).singleElement()
                .satisfies(r -> assertThat(r.clipKey()).isEqualTo("clips/" + cameraA + "/" + id + ".mp4"));
    }

    /**
     * 읽기 방어(7b938cc)는 그대로: 접두어 검사 이전에 저장됐을 수 있는 다른 카메라의 클립 행은 A 의 피드·인덱싱에 보이지 않고, B 의 주인은
     * A 의 이벤트를 보지 못한다.
     */
    @Test
    void aForeignClipRowStoredBeforeThePrefixCheckIsNeverShown() {
        String id = uniqueId();
        assertThat(send(channelA, fall(id, cameraA)).getAccepted()).isTrue();
        jdbc.sql("""
                        insert into clips (event_id, camera_id, object_key, content_type, size_bytes, keyframe_key)
                        values (:id, :camera, 'clips/legacy.mp4', 'video/mp4', 1, 'keyframes/legacy.jpg')
                        """).param("id", id).param("camera", cameraB).update();

        assertThat(feed.byIds(ownerA, List.of(id))).singleElement()
                .satisfies(r -> assertThat(r.clipKey()).isNull());
        assertThat(feed.byIds(ownerB, List.of(id))).isEmpty();
        assertThat(index.due(Instant.now(), 100_000, 100_000, 5, true))
                .filteredOn(t -> t.eventId().equals(id))
                .allSatisfy(t -> {
                    assertThat(t.needsImage()).isFalse();
                    assertThat(t.keyframeKey()).isNull();
                });
    }

    // ---------------------------------------------------------------- event_id 접두어 (사용자 결정 12-03 (A))

    /**
     * 접두어는 구분자 '-' 까지 비교한다: 카메라 X 는 "X0-…"(카메라 X0 의 id)를 쓸 수 없고, 카메라 X0 은 "X-…" 를 쓸 수 없다.
     * 메타·클립 둘 다.
     */
    @Test
    void aPrefixThatIsOnlyTheStartOfAnotherCameraIdIsRefused() throws Exception {
        String longer = cameraA + "0";                        // cam-1 과 cam-10 관계
        ManagedChannel channelLonger = channel(longer, SECRET_B);
        try {
            assertDenied(() -> send(channelA, fall(idFor(longer), cameraA)));
            assertDenied(() -> send(channelLonger, fall(idFor(cameraA), longer)));
            byte[] video = bytes(20_000, 11);
            assertDenied(() -> upload(channelA, header(idFor(longer), cameraA, video.length).build(), video));
            assertThat(send(channelLonger, fall(idFor(longer), longer)).getAccepted()).isTrue();
            assertThat(send(channelA, fall(idFor(cameraA), cameraA)).getAccepted()).isTrue();
        } finally {
            channelLonger.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
        }
    }

    /**
     * extra_event_ids 가 하나라도 다른 카메라 id 면 클립 전체를 거부한다(정상 엣지는 만들 수 없는 헤더 — 결함·위조 신호). 공백은 무해한
     * 결함이라 S2 처럼 걸러 낸다. 거부되면 대표 클립도 저장되지 않는다.
     */
    @Test
    void oneForeignExtraEventIdRefusesTheWholeClip() throws Exception {
        String rep = uniqueId();
        byte[] video = bytes(20_000, 12);
        assertDenied(() -> upload(channelA, header(rep, cameraA, video.length)
                .addExtraEventIds(uniqueId()).addExtraEventIds(idFor(cameraB)).build(), video));
        assertThat(jdbc.sql("select count(*) from clips where event_id = ?").param(rep).query(Integer.class).single())
                .isZero();
        assertNoObject("clips/" + cameraA + "/" + rep + ".mp4");

        String ok = uniqueId();
        assertThat(upload(channelA, header(rep, cameraA, video.length).addExtraEventIds(ok).addExtraEventIds("")
                .build(), video).getAccepted()).isTrue();
        assertThat(jdbc.sql("select event_id from clip_event_links where clip_event_id = ?").param(rep)
                .query(String.class).list()).containsExactly(ok);
    }

    /** 같은 event_id 의 이벤트를 B 가 보내면 거부 — A 의 이벤트 행·raw 그대로, B 의 감지 행·사진 없음. */
    @Test
    void anotherCameraCannotReuseMyEventIdForEventsOrDetections() {
        String fallId = uniqueId();
        assertThat(send(channelA, fall(fallId, cameraA)).getAccepted()).isTrue();
        byte[] rawBefore = raw(fallId);

        assertDenied(() -> send(channelB, unknown(fallId, cameraB)));
        assertDenied(() -> send(channelB, fall(fallId, cameraB)));

        assertThat(jdbc.sql("select camera_id from events where event_id = ?").param(fallId).query(String.class).single())
                .isEqualTo(cameraA);
        assertThat(raw(fallId)).isEqualTo(rawBefore);
        assertThat(jdbc.sql("select count(*) from unknowns where event_id = ?").param(fallId).query(Integer.class).single())
                .isZero();
        assertThat(feed.byIds(ownerB, List.of(fallId))).isEmpty();

        String unknownId = uniqueId();
        assertThat(send(channelA, unknown(unknownId, cameraA)).getAccepted()).isTrue();
        assertDenied(() -> send(channelB, unknown(unknownId, cameraB)));
        assertThat(jdbc.sql("select camera_id from unknowns where event_id = ?").param(unknownId)
                .query(String.class).list()).containsExactly(cameraA);
    }

    /** 같은 카메라의 재전송은 그대로 멱등(ack) — 위 거부가 정상 경로를 막지 않는다. */
    @Test
    void sameCameraRetransmissionStillAcks() throws Exception {
        String id = uniqueId();
        byte[] video = bytes(30_000, 9);
        assertThat(send(channelA, fall(id, cameraA)).getAccepted()).isTrue();
        assertThat(send(channelA, fall(id, cameraA)).getAccepted()).isTrue();
        assertThat(upload(channelA, header(id, cameraA, video.length).build(), video).getAccepted()).isTrue();
        assertThat(upload(channelA, header(id, cameraA, video.length).build(), video).getAccepted()).isTrue();
        assertThat(feed.byIds(ownerA, List.of(id))).singleElement()
                .satisfies(r -> assertThat(r.clipKey()).isEqualTo("clips/" + cameraA + "/" + id + ".mp4"));
    }

    // ---------------------------------------------------------------- helpers

    private ManagedChannel channel(String cameraId, String secret) {
        DeviceTestCredentials.provision(jdbc, passwordEncoder, cameraId, secret);
        return ManagedChannelBuilder.forAddress("127.0.0.1", GRPC_PORT).usePlaintext()
                .intercept(DeviceTestCredentials.attach(cameraId, secret)).build();
    }

    private long newOwner(String cameraId) {
        long id = jdbc.sql("insert into users (username, password_hash, role, credentials_changed_at) values (:u, '{noop}x', 'USER', now()) returning id")
                .param("u", "iso-" + UUID.randomUUID()).query(Long.class).single();
        jdbc.sql("update cameras set owner_id = :o, claimed_at = now() where camera_id = :c")
                .param("o", id).param("c", cameraId).update();
        return id;
    }

    private static Ack send(ManagedChannel channel, EventDTO event) {
        return EdgeEventServiceGrpc.newBlockingStub(channel).withDeadlineAfter(15, TimeUnit.SECONDS).sendMetadata(event);
    }

    private static Ack upload(ManagedChannel channel, ClipHeader header, byte[] data) throws Exception {
        CompletableFuture<Ack> result = new CompletableFuture<>();
        StreamObserver<ClipChunk> requests = EdgeEventServiceGrpc.newStub(channel)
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
        requests.onNext(ClipChunk.newBuilder().setHeader(header).build());
        for (int off = 0; off < data.length; off += 64 * 1024) {
            int n = Math.min(64 * 1024, data.length - off);
            requests.onNext(ClipChunk.newBuilder().setData(ByteString.copyFrom(data, off, n)).build());
        }
        requests.onCompleted();
        try {
            return result.get(30, TimeUnit.SECONDS);
        } catch (java.util.concurrent.ExecutionException e) {
            throw (Exception) e.getCause();
        }
    }

    private interface Call {
        Object run() throws Exception;
    }

    private static void assertDenied(Call call) {
        assertThatThrownBy(call::run).isInstanceOf(StatusRuntimeException.class)
                .satisfies(e -> assertThat(Status.fromThrowable(e).getCode()).isEqualTo(Status.Code.PERMISSION_DENIED));
    }

    private static ClipHeader.Builder header(String eventId, String cameraId, long totalBytes) {
        return ClipHeader.newBuilder().setEventId(eventId).setCameraId(cameraId)
                .setStartWallMs(1_762_199_992_000L).setEndWallMs(1_762_200_002_000L).setEventWallMs(1_762_200_000_000L)
                .setContentType("video/mp4").setWidth(640).setHeight(360).setFps(15).setTotalBytes(totalBytes);
    }

    private static EventDTO fall(String eventId, String cameraId) {
        return EventDTO.newBuilder().setEventId(eventId).setCameraId(cameraId).setType(EventType.EVENT_TYPE_FALL)
                .setTrackId(7).setWallTimeUnixMs(System.currentTimeMillis())
                .setFall(FallData.newBuilder().setAspectBefore(2.5f).setAspectAfter(0.6f)).build();
    }

    /** 합성 감지 — 사진은 임의 바이트, 임베딩은 시드 고정 난수(실제 얼굴·벡터 아님). */
    private static EventDTO unknown(String eventId, String cameraId) {
        UnknownData.Builder u = UnknownData.newBuilder().setProfileId("unknown-9")
                .setSnapshotJpeg(ByteString.copyFrom(bytes(300, 10))).setBestScore(-1f);
        Random r = new Random(512);
        for (int i = 0; i < 512; i++) {
            u.addEmbedding((float) r.nextGaussian());
        }
        return EventDTO.newBuilder().setEventId(eventId).setCameraId(cameraId)
                .setType(EventType.EVENT_TYPE_UNKNOWN_DETECTED).setClassId(0).setTrackId(11).setProfileId("unknown-9")
                .setWallTimeUnixMs(System.currentTimeMillis()).setUnknown(u).build();
    }

    private Map<String, Object> clipRow(String eventId) {
        return jdbc.sql("select camera_id, object_key from clips where event_id = ?").param(eventId).query().singleRow();
    }

    private byte[] raw(String eventId) {
        return jdbc.sql("select raw from events where event_id = ?").param(eventId).query(byte[].class).single();
    }

    private byte[] object(String key) {
        return s3.getObjectAsBytes(b -> b.bucket(s3Props.bucket()).key(key)).asByteArray();
    }

    private void assertNoObject(String key) {
        assertThatThrownBy(() -> s3.headObject(b -> b.bucket(s3Props.bucket()).key(key)))
                .isInstanceOf(NoSuchKeyException.class);
    }

    private static byte[] bytes(int n, long seed) {
        byte[] b = new byte[n];
        new Random(seed).nextBytes(b);
        return b;
    }

    /** A 의 event_id — 엣지 형식 "<camera_id>-…". B 가 이 id 를 쓰면 접두어 검사가 먼저 거부한다(7b938cc 의 저장 방어는 그 뒤에). */
    private String uniqueId() {
        return idFor(cameraA);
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
