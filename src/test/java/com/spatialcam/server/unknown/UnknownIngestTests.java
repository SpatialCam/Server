package com.spatialcam.server.unknown;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.io.IOException;
import java.net.ServerSocket;
import java.time.Duration;
import java.util.List;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;

import com.google.protobuf.ByteString;
import com.spatialcam.edge.event.v1.EdgeEventServiceGrpc;
import com.spatialcam.edge.event.v1.EventDTO;
import com.spatialcam.edge.event.v1.EventType;
import com.spatialcam.edge.event.v1.UnknownData;
import com.spatialcam.server.S3TestcontainersConfiguration;
import com.spatialcam.server.TestcontainersConfiguration;
import com.spatialcam.server.device.DeviceTestCredentials;
import com.spatialcam.server.event.EventMapper;
import com.spatialcam.server.event.EventStore;
import com.spatialcam.server.storage.S3Properties;

import io.grpc.ManagedChannel;
import software.amazon.awssdk.services.s3.S3Client;

/**
 * Unknown 감지 수신 (REQ-02 "Unknown 수신" 단계): 후보 기록, 1회 알림, 스냅샷 비동기 이전, 백필.
 */
@SpringBootTest(properties = {
        "spatialcam.s3.timeout=3s",
        "spatialcam.unknown.snapshot-retry-ms=1000"   // sweep 을 1 s 로 — 장애 복구를 테스트 시간 안에
})
@Import({TestcontainersConfiguration.class, S3TestcontainersConfiguration.class,
        UnknownIngestTests.RecordingNotifierConfig.class})
class UnknownIngestTests {

    private static final int GRPC_PORT = freePort();

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        registry.add("spring.grpc.server.port", () -> GRPC_PORT);
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class RecordingNotifierConfig {
        @Bean
        @Primary
        RecordingNotifier recordingNotifier() {
            return new RecordingNotifier();
        }
    }

    static class RecordingNotifier implements UnknownNotifier {
        final List<UnknownDetection> received = new CopyOnWriteArrayList<>();

        @Override
        public void newUnknown(UnknownDetection detection) {
            received.add(detection);
        }

        long countFor(String eventId) {
            return received.stream().filter(d -> d.eventId().equals(eventId)).count();
        }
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
    RecordingNotifier notifier;

    @Autowired
    EventStore eventStore;

    @Autowired
    UnknownBackfill backfill;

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

    // ---------------------------------------------------------------- 정상

    @Test
    void unknownIsRecordedWithEmbeddingAndSnapshotMovesToStorage() {
        String id = uniqueId();
        byte[] jpeg = randomBytes(4_000);

        assertThat(send(unknownEvent(id, "unknown-3", jpeg, 512)).getAccepted()).isTrue();

        assertThat(jdbc.sql("select local_id from unknowns where event_id = ?").param(id)
                .query(String.class).single()).isEqualTo("unknown-3");
        assertThat(jdbc.sql("select array_length(embedding, 1) from unknowns where event_id = ?").param(id)
                .query(Integer.class).single()).isEqualTo(512);
        assertThat(notifier.countFor(id)).isEqualTo(1);

        await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                assertThat(snapshotStatus(id)).isEqualTo("stored"));
        assertThat(objectBytes("snapshots/" + id + ".jpg")).isEqualTo(jpeg);
    }

    // ---------------------------------------------------------------- 멱등 + 1회 알림

    @Test
    void retransmissionRecordsOnceAndNotifiesOnce() {
        String id = uniqueId();
        EventDTO event = unknownEvent(id, "unknown-4", randomBytes(1_000), 512);

        assertThat(send(event).getAccepted()).isTrue();
        assertThat(send(event).getAccepted()).isTrue();

        assertThat(jdbc.sql("select count(*) from unknowns where event_id = ?").param(id)
                .query(Integer.class).single()).isEqualTo(1);
        assertThat(notifier.countFor(id)).isEqualTo(1);
    }

    @Test
    void missingSnapshotIsMarkedAbsentNotRetriedForever() {
        String id = uniqueId();

        assertThat(send(unknownEvent(id, "unknown-5", new byte[0], 512)).getAccepted()).isTrue();

        await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                assertThat(snapshotStatus(id)).isEqualTo("absent"));
    }

    // ---------------------------------------------------------------- 스토리지 장애가 메타 수신을 막지 않음

    @Test
    void storageOutageDoesNotBlockIngestAndSnapshotCatchesUpLater() {
        String id = uniqueId();
        byte[] jpeg = randomBytes(3_000);
        var docker = s3Container.getDockerClient();

        docker.pauseContainerCmd(s3Container.getContainerId()).exec();
        try {
            long t0 = System.nanoTime();
            // 스토리지가 죽어도 이벤트는 바로 accepted — 엣지 FIFO 를 막지 않는다
            assertThat(send(unknownEvent(id, "unknown-6", jpeg, 512)).getAccepted()).isTrue();
            assertThat(Duration.ofNanos(System.nanoTime() - t0)).isLessThan(Duration.ofSeconds(2));
            assertThat(snapshotStatus(id)).isEqualTo("pending");
        } finally {
            docker.unpauseContainerCmd(s3Container.getContainerId()).exec();
        }

        // 복구 후 sweep(테스트 1 s)이 올린다
        await().atMost(Duration.ofSeconds(20)).untilAsserted(() ->
                assertThat(snapshotStatus(id)).isEqualTo("stored"));
        assertThat(objectBytes("snapshots/" + id + ".jpg")).isEqualTo(jpeg);
    }

    // ---------------------------------------------------------------- 이 기능 이전에 받은 이벤트 백필

    @Test
    void eventsStoredBeforeThisFeatureAreBackfilledWithoutNotification() {
        String id = uniqueId();
        byte[] jpeg = randomBytes(2_000);
        // 1~3단계 서버처럼 events 행만 저장 (unknowns 없음)
        eventStore.saveIfAbsent(EventMapper.toRecord(unknownEvent(id, "unknown-7", jpeg, 512)));

        backfill.backfill();

        assertThat(jdbc.sql("select local_id from unknowns where event_id = ?").param(id)
                .query(String.class).single()).isEqualTo("unknown-7");
        assertThat(notifier.countFor(id)).isZero();   // 과거 감지로 알림 폭탄을 보내지 않음
        await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                assertThat(snapshotStatus(id)).isEqualTo("stored"));
        assertThat(objectBytes("snapshots/" + id + ".jpg")).isEqualTo(jpeg);
    }

    // ---------------------------------------------------------------- helpers

    private com.spatialcam.edge.event.v1.Ack send(EventDTO event) {
        return EdgeEventServiceGrpc.newBlockingStub(channel)
                .withDeadlineAfter(15, TimeUnit.SECONDS)
                .sendMetadata(event);
    }

    private static EventDTO unknownEvent(String eventId, String localId, byte[] jpeg, int dim) {
        UnknownData.Builder u = UnknownData.newBuilder()
                .setProfileId(localId)
                .setSnapshotJpeg(ByteString.copyFrom(jpeg))
                .setBestScore(-1f);
        Random r = new Random(dim);
        for (int i = 0; i < dim; i++) {
            u.addEmbedding((float) r.nextGaussian());
        }
        return EventDTO.newBuilder()
                .setEventId(eventId)
                .setCameraId("cam-test")
                .setType(EventType.EVENT_TYPE_UNKNOWN_DETECTED)
                .setClassId(0)
                .setTrackId(11)
                .setProfileId(localId)
                .setWallTimeUnixMs(1_762_200_000_000L)
                .setUnknown(u)
                .build();
    }

    private String snapshotStatus(String eventId) {
        return jdbc.sql("select snapshot_status from unknowns where event_id = ?").param(eventId)
                .query(String.class).single();
    }

    private byte[] objectBytes(String key) {
        return s3.getObjectAsBytes(b -> b.bucket(s3Props.bucket()).key(key)).asByteArray();
    }

    private static byte[] randomBytes(int n) {
        byte[] b = new byte[n];
        new Random(n).nextBytes(b);
        return b;
    }

    /** 엣지 형식 "<camera_id>-…" — 서버가 접두어를 검사한다(DeviceContext.checkEventId). */
    private static String uniqueId() {
        return "cam-test-" + UUID.randomUUID();
    }

    private static int freePort() {
        try (ServerSocket s = new ServerSocket(0)) {
            return s.getLocalPort();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }
}