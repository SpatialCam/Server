package com.spatialcam.server.unknown;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import java.io.IOException;
import java.net.ServerSocket;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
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
import software.amazon.awssdk.services.s3.model.NoSuchKeyException;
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
    UnknownIngest ingest;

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

    /**
     * 수신 상한 16 MiB(application.properties): 옛 기본값 4 MiB 를 넘는 사진(엣지 F — 장면 사진 + 원본 crop)도 받는다.
     * 상한을 넘으면 RESOURCE_EXHAUSTED — 엣지는 그 코드가 반복되면 그 레코드만 dead-letter 로 보낸다(엣지 안전망).
     */
    @Test
    void aDetectionAboveTheOldFourMebibyteDefaultIsAccepted() {
        String id = uniqueId();
        byte[] jpeg = randomBytes(6 * 1024 * 1024);

        assertThat(send(unknownEvent(id, "unknown-3", jpeg, 512)).getAccepted()).isTrue();
        await().atMost(Duration.ofSeconds(20)).untilAsserted(() ->
                assertThat(snapshotStatus(id)).isEqualTo("stored"));
        assertThat(objectBytes("snapshots/" + id + ".jpg")).isEqualTo(jpeg);
    }

    /**
     * 사용자가 지운 감지(V23 deleted_events)의 재전송: 받은 것으로 응답하되 이벤트 행도 감지 행도 만들지 않는다 — 감지 행이 생기면
     * 이벤트 없는 후보가 목록에 다시 나타나고, 거부하면 엣지가 계속 재전송하거나 dead-letter 로 보낸다.
     */
    @Test
    void aDeletedDetectionIsAcknowledgedButNotStoredAgain() {
        String id = uniqueId();
        jdbc.sql("insert into deleted_events (event_id, camera_id) values (?, 'cam-test')").param(id).update();

        assertThat(send(unknownEvent(id, "unknown-3", randomBytes(2_000), 512)).getAccepted()).isTrue();

        assertThat(jdbc.sql("select count(*) from events where event_id = ?").param(id).query(Integer.class).single())
                .isZero();
        assertThat(jdbc.sql("select count(*) from unknowns where event_id = ?").param(id).query(Integer.class).single())
                .isZero();
    }

    @Test
    void aMessageAboveTheLimitIsResourceExhausted() {
        String id = uniqueId();
        assertThatThrownBy(() -> send(unknownEvent(id, "unknown-3", randomBytes(17 * 1024 * 1024), 512)))
                .isInstanceOfSatisfying(io.grpc.StatusRuntimeException.class, e ->
                        assertThat(e.getStatus().getCode()).isEqualTo(io.grpc.Status.Code.RESOURCE_EXHAUSTED));
        assertThat(jdbc.sql("select count(*) from events where event_id = ?").param(id).query(Integer.class).single())
                .isZero();
    }

    /**
     * 장면 사진(scene_jpeg)은 S7 전까지 받되 버린다 — 이벤트는 수용하고, events.raw·payload 어디에도 남지 않는다(계약: raw·DB 행 금지).
     * 얼굴 crop·벡터는 평소대로.
     */
    @Test
    void aScenePhotoIsAcceptedButNeverStoredInTheEventRow() throws Exception {
        String id = uniqueId();
        EventDTO withScene = unknownEvent(id, "unknown-3", randomBytes(4_000), 512).toBuilder()
                .setUnknown(unknownEvent(id, "unknown-3", randomBytes(4_000), 512).getUnknown().toBuilder()
                        .setSceneJpeg(ByteString.copyFrom(randomBytes(9_000))))
                .build();

        assertThat(send(withScene).getAccepted()).isTrue();

        byte[] raw = jdbc.sql("select raw from events where event_id = ?").param(id).query(byte[].class).single();
        EventDTO stored = EventDTO.parseFrom(raw);
        assertThat(stored.getUnknown().getSceneJpeg().isEmpty()).isTrue();
        assertThat(stored.getUnknown().getSnapshotJpeg().size()).isEqualTo(4_000);
        assertThat(jdbc.sql("select payload::text from events where event_id = ?").param(id).query(String.class).single())
                .doesNotContain("sceneJpeg");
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

    // ---------------------------------------------------------------- 지운 사람의 늦게 도착한 감지 (사용자 결정 12-03)

    /**
     * 같은 camera·local_id 의 최신 감지가 삭제된 프로필에 묶여 있으면: events.raw 에 사진·벡터가 없고, 감지 행은 그 삭제된 프로필에 묶인
     * 'deleted'(embedding 없음), 알림·사진 업로드 없음. 재전송도 그대로.
     */
    @Test
    void aLateDetectionOfADeletedPersonKeepsNoFaceData() {
        String local = uniqueLocal();
        Instant t0 = Instant.now().minusSeconds(3600).truncatedTo(ChronoUnit.MILLIS);
        String gone = deletedPersonSeenAt(local, t0);
        String id = uniqueId();
        EventDTO late = unknownEvent(id, local, randomBytes(1_500), 512, t0.plusSeconds(60).toEpochMilli());

        assertThat(send(late).getAccepted()).isTrue();
        assertThat(send(late).getAccepted()).isTrue();

        assertNoFaceDataInRaw(id);
        assertThat(jdbc.sql("select profile_id, snapshot_status, embedding is null as no_embedding from unknowns"
                        + " where event_id = ?").param(id).query().singleRow())
                .containsEntry("profile_id", gone).containsEntry("snapshot_status", "deleted")
                .containsEntry("no_embedding", true);
        assertThat(notifier.countFor(id)).isZero();
        assertThat(jdbc.sql("select count(*) from unknowns where profile_id is null and event_id = ?").param(id)
                .query(Integer.class).single()).isZero();                       // 후보 목록에 없다
        assertThatThrownBy(() -> objectBytes("snapshots/" + id + ".jpg")).isInstanceOf(NoSuchKeyException.class);
    }

    /** 번호가 재사용된 뒤(더 늦은 미할당 감지 = 다른 사람)의 감지는 평소대로 — 사진·벡터를 남기고 올린다. */
    @Test
    void afterTheLocalIdIsReusedDetectionsAreKeptAsUsual() {
        String local = uniqueLocal();
        Instant t0 = Instant.now().minusSeconds(3600).truncatedTo(ChronoUnit.MILLIS);
        deletedPersonSeenAt(local, t0);
        jdbc.sql("""
                        insert into unknowns (event_id, camera_id, local_id, detected_at, snapshot_status)
                        values (:id, 'cam-test', :local, :at, 'absent')
                        """).param("id", uniqueId()).param("local", local)
                .param("at", OffsetDateTime.ofInstant(t0.plusSeconds(100), ZoneOffset.UTC)).update();   // 새 사람
        String id = uniqueId();
        byte[] jpeg = randomBytes(1_700);

        assertThat(send(unknownEvent(id, local, jpeg, 512, t0.plusSeconds(200).toEpochMilli())).getAccepted()).isTrue();

        assertThat(jdbc.sql("select array_length(embedding, 1) from unknowns where event_id = ?").param(id)
                .query(Integer.class).single()).isEqualTo(512);
        assertThat(notifier.countFor(id)).isEqualTo(1);
        await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> assertThat(snapshotStatus(id)).isEqualTo("stored"));
    }

    /**
     * 판정(저장 전)과 감지 기록 사이에 프로필이 지워진 경쟁: 이벤트는 얼굴 데이터와 함께 저장됐지만, 기록 문장이 지운 사람으로 판정하면
     * raw 에서도 뺀다.
     */
    @Test
    void aDeletionRacingTheIngestStillScrubsTheRawEvent() {
        String local = uniqueLocal();
        Instant t0 = Instant.now().minusSeconds(3600).truncatedTo(ChronoUnit.MILLIS);
        String id = uniqueId();
        EventDTO event = unknownEvent(id, local, randomBytes(1_200), 512, t0.plusSeconds(60).toEpochMilli());
        eventStore.saveIfAbsent(EventMapper.toRecord(event));                 // 판정 시점엔 아직 안 지워짐
        deletedPersonSeenAt(local, t0);                                         // 그 사이 삭제

        DeviceTestCredentials.runAs("cam-test", () -> ingest.onEventStored(event));

        assertNoFaceDataInRaw(id);
        assertThat(snapshotStatus(id)).isEqualTo("deleted");
        assertThat(notifier.countFor(id)).isZero();
    }

    /** 백필도 같은 규칙: 지운 사람의 감지는 'deleted' 행 + raw 에서 얼굴 데이터 제거, 사진 업로드 없음. */
    @Test
    void backfillAppliesTheSameRule() {
        String local = uniqueLocal();
        Instant t0 = Instant.now().minusSeconds(3600).truncatedTo(ChronoUnit.MILLIS);
        deletedPersonSeenAt(local, t0);
        String id = uniqueId();
        eventStore.saveIfAbsent(EventMapper.toRecord(
                unknownEvent(id, local, randomBytes(1_300), 512, t0.plusSeconds(60).toEpochMilli())));

        backfill.backfill();

        assertThat(snapshotStatus(id)).isEqualTo("deleted");
        assertNoFaceDataInRaw(id);
    }

    /** 삭제된 프로필 + 그 사람으로 묶인 감지 1건(t0) — 프로필 삭제가 남기는 모양(V12). @return 프로필 id */
    private String deletedPersonSeenAt(String localId, Instant at) {
        String profile = "p-" + UUID.randomUUID();
        jdbc.sql("insert into profiles (profile_id, camera_id, version, deleted) values (:id, 'cam-test', 1, true)")
                .param("id", profile).update();
        jdbc.sql("""
                        insert into unknowns (event_id, camera_id, local_id, detected_at, profile_id, snapshot_status)
                        values (:id, 'cam-test', :local, :at, :profile, 'deleted')
                        """).param("id", uniqueId()).param("local", localId)
                .param("at", OffsetDateTime.ofInstant(at, ZoneOffset.UTC)).param("profile", profile).update();
        return profile;
    }

    private void assertNoFaceDataInRaw(String eventId) {
        byte[] raw = jdbc.sql("select raw from events where event_id = ?").param(eventId).query(byte[].class).single();
        try {
            EventDTO stored = EventDTO.parseFrom(raw);
            assertThat(stored.getUnknown().getSnapshotJpeg().isEmpty()).isTrue();
            assertThat(stored.getUnknown().getEmbeddingCount()).isZero();
            assertThat(stored.getUnknown().getProfileId()).isNotBlank();   // 나머지 필드는 그대로
        } catch (com.google.protobuf.InvalidProtocolBufferException e) {
            throw new AssertionError(e);
        }
    }

    private static String uniqueLocal() {
        return "unknown-" + (100_000 + new Random().nextInt(900_000));
    }

    // ---------------------------------------------------------------- helpers

    private com.spatialcam.edge.event.v1.Ack send(EventDTO event) {
        return EdgeEventServiceGrpc.newBlockingStub(channel)
                .withDeadlineAfter(15, TimeUnit.SECONDS)
                .sendMetadata(event);
    }

    private static EventDTO unknownEvent(String eventId, String localId, byte[] jpeg, int dim) {
        return unknownEvent(eventId, localId, jpeg, dim, 1_762_200_000_000L);
    }

    private static EventDTO unknownEvent(String eventId, String localId, byte[] jpeg, int dim, long wallMs) {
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
                .setWallTimeUnixMs(wallMs)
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