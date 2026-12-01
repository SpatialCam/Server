package com.spatialcam.server.profile;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.client.RestClient;
import org.testcontainers.containers.GenericContainer;

import com.google.protobuf.ByteString;
import com.spatialcam.edge.event.v1.EventDTO;
import com.spatialcam.edge.event.v1.EventType;
import com.spatialcam.edge.event.v1.UnknownData;
import com.spatialcam.server.S3TestcontainersConfiguration;
import com.spatialcam.server.TestcontainersConfiguration;
import com.spatialcam.server.event.EventRecord;
import com.spatialcam.server.event.EventStore;
import com.spatialcam.server.storage.ObjectStorage;
import com.spatialcam.server.storage.S3Properties;
import com.spatialcam.server.unknown.SnapshotMaterializer;
import com.spatialcam.server.unknown.UnknownDetection;
import com.spatialcam.server.unknown.UnknownStore;

import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.NoSuchKeyException;

/**
 * 프로필 삭제 = 생체 정보 실제 삭제(V12, 사용자 결정 2026-12-01). 실제 Postgres + S3 호환 스토리지, 삭제는 REST 로.
 * 감지는 수신 경로가 남기는 상태를 직접 만든다: events.raw(얼굴 사진·Re-ID 벡터가 든 UnknownDetected) + unknowns 행
 * (+ 업로드된 사진). 주기 sweep 은 시험 중 끼어들지 않게 늦추고 필요할 때 직접 부른다.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.grpc.server.port=0",
        "spatialcam.auth.jwt-secret=dGVzdC1qd3Qtc2VjcmV0LTAxMjM0NTY3ODlhYmNkZWY=",
        "spatialcam.profile.erase-initial-delay-ms=3600000",
        "spatialcam.unknown.snapshot-retry-ms=3600000",
        "spatialcam.s3.timeout=3s"
})
@Import({TestcontainersConfiguration.class, S3TestcontainersConfiguration.class})
class ProfileErasureTests {

    static final String PASSWORD = "quiet-erase-river";

    @Value("${local.server.port}")
    int port;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    EventStore events;

    @Autowired
    UnknownStore unknowns;

    @Autowired
    ObjectStorage storage;

    @Autowired
    S3Client s3;

    @Autowired
    S3Properties s3Props;

    @Autowired
    DetectionEraser eraser;

    @Autowired
    SnapshotMaterializer materializer;

    @Autowired
    @Qualifier("s3Container")
    GenericContainer<?> s3Container;

    private RestClient http;
    private String camera;

    /** 가입한 사용자 + 그 사용자의 카메라. */
    private record Owner(RestClient http, String camera) {
    }

    @BeforeEach
    void setUp() {
        Owner me = newOwner();
        http = me.http();
        camera = me.camera();
    }

    private Owner newOwner() {
        RestClient anonymous = RestClient.builder().baseUrl("http://localhost:" + port)
                .defaultStatusHandler(HttpStatusCode::isError, (req, res) -> { }).build();
        String username = "u" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        anonymous.post().uri("/api/auth/signup").contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("username", username, "password", PASSWORD, "privacyConsent", true))
                .retrieve().toBodilessEntity();
        String token = (String) anonymous.post().uri("/api/auth/login").contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("username", username, "password", PASSWORD)).retrieve().body(Map.class).get("access_token");
        String cameraId = "cam-" + UUID.randomUUID();
        jdbc.sql("""
                        insert into cameras (camera_id, secret_hash, owner_id, claimed_at)
                        values (:camera, '{noop}unused', (select id from users where username = :user), now())
                        """)
                .param("camera", cameraId).param("user", username).update();
        return new Owner(anonymous.mutate().defaultHeader(HttpHeaders.AUTHORIZATION, "Bearer " + token).build(), cameraId);
    }

    @Test
    void deletingAPersonErasesTheirFaceDataButKeepsTheDetectionRecords() throws Exception {
        String stored = detection("unknown-1", true);      // 사진이 이미 올라간 감지
        String pending = detection("unknown-2", false);    // 아직 업로드 전(pending)
        String someoneElse = detection("unknown-3", true); // 다른 사람 — 건드리면 안 됨
        byte[] someoneElsesRaw = raw(someoneElse);
        String mom = register("엄마", stored, pending);

        assertThat(http.delete().uri("/api/profiles/" + mom).retrieve().toBodilessEntity().getStatusCode().value())
                .isEqualTo(204);

        // 커밋과 함께: 상태 deleted·벡터 없음·raw 에서 사진·벡터 제거 — 감지 행과 프로필 연결은 남는다(as-of 근거)
        for (String id : List.of(stored, pending)) {
            assertThat(status(id)).isEqualTo("deleted");
            assertThat(jdbc.sql("select embedding is null and profile_id = ? from unknowns where event_id = ?")
                    .params(mom, id).query(Boolean.class).single()).isTrue();
            EventDTO after = EventDTO.parseFrom(raw(id));
            assertThat(after.getUnknown().getSnapshotJpeg().isEmpty()).isTrue();
            assertThat(after.getUnknown().getEmbeddingCount()).isZero();
            assertThat(after.getEventId()).isEqualTo(id);
            assertThat(after.getCameraId()).isEqualTo(camera);
        }
        // 커밋 뒤(비동기): 스토리지의 사진이 지워지고 키도 비워진다
        await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> {
            assertNoObject("snapshots/" + stored + ".jpg");
            assertThat(snapshotKey(stored)).isNull();
        });

        // 업로드 재시도가 지운 사진을 다시 올리지 않는다(pending → deleted, raw 에도 사진 없음)
        materializer.sweep();
        assertThat(status(pending)).isEqualTo("deleted");
        assertNoObject("snapshots/" + pending + ".jpg");

        // 다른 사람은 그대로
        assertThat(status(someoneElse)).isEqualTo("stored");
        assertThat(objectExists("snapshots/" + someoneElse + ".jpg")).isTrue();
        assertThat(raw(someoneElse)).isEqualTo(someoneElsesRaw);
    }

    @Test
    void profilesDeletedBeforeThisChangeAreErasedByTheSweep() throws Exception {
        String old = detection("unknown-4", true);
        String person = register("아빠", old);
        // 이 기능 이전의 삭제: tombstone 만 있고 감지 데이터는 그대로 남은 상태
        jdbc.sql("update profiles set deleted = true, name = null where profile_id = ?").param(person).update();
        assertThat(status(old)).isEqualTo("stored");

        eraser.sweep();

        assertThat(status(old)).isEqualTo("deleted");
        assertThat(EventDTO.parseFrom(raw(old)).getUnknown().getSnapshotJpeg().isEmpty()).isTrue();
        assertNoObject("snapshots/" + old + ".jpg");
        assertThat(snapshotKey(old)).isNull();
    }

    @Test
    void storageOutageDefersOnlyTheObjectDeletion() {
        String id = detection("unknown-5", true);
        String person = register("민수", id);
        var docker = s3Container.getDockerClient();

        docker.pauseContainerCmd(s3Container.getContainerId()).exec();
        try {
            // 삭제 요청은 스토리지와 무관하게 성공한다 — DB 쪽(상태·raw)은 커밋과 함께 지워진다
            assertThat(http.delete().uri("/api/profiles/" + person).retrieve().toBodilessEntity()
                    .getStatusCode().value()).isEqualTo(204);
            assertThat(status(id)).isEqualTo("deleted");
            assertThat(snapshotKey(id)).isNotNull();   // 아직 못 지움 = 키가 남아 다음 sweep 의 대상
        } finally {
            docker.unpauseContainerCmd(s3Container.getContainerId()).exec();
        }

        eraser.sweep();

        assertNoObject("snapshots/" + id + ".jpg");
        assertThat(snapshotKey(id)).isNull();
    }

    @Test
    void uploadThatOverwroteAnErasedDetectionConvergesBySweep() throws Exception {
        String id = detection("unknown-6", false);
        String person = register("지수", id);
        http.delete().uri("/api/profiles/" + person).retrieve().toBodilessEntity();
        String key = "snapshots/" + id + ".jpg";

        // 이제 업로드 쪽은 지우기로 확정된 감지를 덮어쓰지 못한다
        storage.put(key, new byte[] {(byte) 0xFF, (byte) 0xD8, 5}, "image/jpeg");
        assertThat(unknowns.markSnapshotStored(id, key)).isFalse();
        assertThat(status(id)).isEqualTo("deleted");

        // 이 보강 전의 경합이 남긴 상태(삭제 커밋 뒤 업로드가 stored 로 덮어씀)도 sweep 이 수렴시킨다
        jdbc.sql("update unknowns set snapshot_status = 'stored', snapshot_key = ? where event_id = ?").params(key, id).update();
        eraser.sweep();

        assertThat(status(id)).isEqualTo("deleted");
        assertNoObject(key);
        assertThat(snapshotKey(id)).isNull();
    }

    @Test
    void photoUploadedWithoutItsKeyBeingRecordedIsStillPurged() {
        // put 은 성공했는데 키를 적기 전에 timeout·종료 — 스토리지에 키 없는 사진이 남은 상태
        String id = detection("unknown-7", false);
        String key = "snapshots/" + id + ".jpg";
        storage.put(key, new byte[] {(byte) 0xFF, (byte) 0xD8, 6}, "image/jpeg");
        assertThat(snapshotKey(id)).isNull();
        String person = register("현우", id);

        http.delete().uri("/api/profiles/" + person).retrieve().toBodilessEntity();

        await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> {
            assertNoObject(key);
            assertThat(snapshotKey(id)).isNull();
        });
    }

    @Test
    void anotherUsersPersonIsNeverTouched() throws Exception {
        Owner bob = newOwner();
        String bobsDetection = detection(bob.camera(), "unknown-8", true);
        byte[] bobsRaw = raw(bobsDetection);
        register(bob.http(), "엄마", bobsDetection);
        String mine = detection("unknown-8", true);   // 같은 로컬 id·같은 이름이어도 다른 사용자의 다른 카메라
        String myMom = register("엄마", mine);

        http.delete().uri("/api/profiles/" + myMom).retrieve().toBodilessEntity();
        eraser.sweep();

        await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> assertNoObject("snapshots/" + mine + ".jpg"));
        assertThat(status(bobsDetection)).isEqualTo("stored");
        assertThat(objectExists("snapshots/" + bobsDetection + ".jpg")).isTrue();
        assertThat(raw(bobsDetection)).isEqualTo(bobsRaw);
    }

    // ---------------------------------------------------------------- helpers

    /** 수신 경로의 상태: UnknownDetected events 행(raw 에 사진·벡터) + unknowns 행 (+ stored 면 업로드된 사진). */
    private String detection(String localId, boolean uploaded) {
        return detection(camera, localId, uploaded);
    }

    private String detection(String cameraId, String localId, boolean uploaded) {
        String id = "test-" + UUID.randomUUID();
        Instant at = Instant.now().truncatedTo(ChronoUnit.MILLIS);
        byte[] jpeg = {(byte) 0xFF, (byte) 0xD8, 9, 8, 7, (byte) 0xFF, (byte) 0xD9};
        float[] embedding = new float[512];
        embedding[0] = 1f;
        UnknownData.Builder u = UnknownData.newBuilder().setProfileId(localId)
                .setSnapshotJpeg(ByteString.copyFrom(jpeg)).setBestScore(-1f);
        for (float f : embedding) {
            u.addEmbedding(f);
        }
        byte[] raw = EventDTO.newBuilder().setEventId(id).setCameraId(cameraId)
                .setType(EventType.EVENT_TYPE_UNKNOWN_DETECTED).setProfileId(localId)
                .setWallTimeUnixMs(at.toEpochMilli()).setUnknown(u).build().toByteArray();
        assertThat(events.saveIfAbsent(new EventRecord(id, cameraId, EventType.EVENT_TYPE_UNKNOWN_DETECTED.getNumber(), 1, 0,
                null, null, null, null, localId, false, null, at, raw, List.of()))).isTrue();
        unknowns.insertIfAbsent(new UnknownDetection(id, cameraId, localId, at, embedding, -1f, null));
        if (uploaded) {
            String key = "snapshots/" + id + ".jpg";
            storage.put(key, jpeg, "image/jpeg");
            unknowns.markSnapshotStored(id, key);
        }
        return id;
    }

    private String register(String name, String... unknownEventIds) {
        return register(http, name, unknownEventIds);
    }

    private String register(RestClient client, String name, String... unknownEventIds) {
        ResponseEntity<Map> res = client.post().uri("/api/profiles").contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("name", name, "unknownEventIds", List.of(unknownEventIds))).retrieve().toEntity(Map.class);
        assertThat(res.getStatusCode().value()).as("register %s", res.getBody()).isEqualTo(201);
        return (String) res.getBody().get("profileId");
    }

    private String status(String eventId) {
        return jdbc.sql("select snapshot_status from unknowns where event_id = ?").param(eventId)
                .query(String.class).single();
    }

    private String snapshotKey(String eventId) {
        List<String> keys = jdbc.sql("select snapshot_key from unknowns where event_id = ?").param(eventId)
                .query((rs, n) -> rs.getString(1)).list();
        assertThat(keys).hasSize(1);
        return keys.get(0);
    }

    private byte[] raw(String eventId) {
        return jdbc.sql("select raw from events where event_id = ?").param(eventId).query(byte[].class).single();
    }

    private void assertNoObject(String key) {
        assertThatThrownBy(() -> s3.headObject(b -> b.bucket(s3Props.bucket()).key(key)))
                .isInstanceOf(NoSuchKeyException.class);
    }

    private boolean objectExists(String key) {
        try {
            s3.headObject(b -> b.bucket(s3Props.bucket()).key(key));
            return true;
        } catch (NoSuchKeyException e) {
            return false;
        }
    }
}
