package com.spatialcam.server.event;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.net.ServerSocket;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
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
import org.testcontainers.postgresql.PostgreSQLContainer;

import com.spatialcam.edge.event.v1.Ack;
import com.spatialcam.edge.event.v1.EdgeEventServiceGrpc;
import com.spatialcam.edge.event.v1.EventDTO;
import com.spatialcam.edge.event.v1.EventType;
import com.spatialcam.edge.event.v1.FallData;
import com.spatialcam.edge.event.v1.Rect;
import com.spatialcam.edge.event.v1.SceneObject;
import com.spatialcam.server.TestcontainersConfiguration;
import com.spatialcam.server.device.DeviceTestCredentials;

import io.grpc.ManagedChannel;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;

/**
 * SendMetadata 계약 통합 테스트
 *
 * <p>엣지와 같은 경로로 검증한다: 실제 Netty gRPC 서버(TCP) + 실제 Postgres(Testcontainers).
 * 각 테스트는 고유 event_id 를 쓰므로 테스트 간 DB 정리가 필요 없다.
 */
@SpringBootTest(properties = {
        // DB 무응답 시나리오를 수 초 안에 끝내기 위해 테스트에서만 줄인다 (운영 10 s)
        "spring.datasource.hikari.data-source-properties.socketTimeout=3"
})
@Import(TestcontainersConfiguration.class)
class EdgeEventGrpcServiceTests {

    private static final int GRPC_PORT = freePort();

    @DynamicPropertySource
    static void grpcPort(DynamicPropertyRegistry registry) {
        registry.add("spring.grpc.server.port", () -> GRPC_PORT);
    }

    @Autowired
    JdbcClient jdbc;

    @Autowired
    PasswordEncoder passwordEncoder;

    @Autowired
    PostgreSQLContainer postgres;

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

    // ---------------------------------------------------------------- 1. 멱등

    @Test
    void sameEventTwiceIsStoredOnceAndAcceptedBothTimes() {
        String id = uniqueId();

        assertThat(send(fallEvent(id)).getAccepted()).isTrue();
        assertThat(send(fallEvent(id)).getAccepted()).isTrue();   // ack 유실 후 엣지 재전송 상황

        assertThat(rowCount(id)).isEqualTo(1);
    }

    // ---------------------------------------------------------------- 2. enum forward-compat

    @Test
    void unknownEventTypeIsStoredAsNumberAndAccepted() {
        String id = uniqueId();
        EventDTO future = fallEvent(id).toBuilder()
                .setTypeValue(99)   // 서버가 모르는 값 (엣지가 먼저 추가한 상황)
                .clearPayload()
                .build();

        assertThat(send(future).getAccepted()).isTrue();

        assertThat(jdbc.sql("select type from events where event_id = ?").param(id)
                .query(Integer.class).single()).isEqualTo(99);
        assertThat(jdbc.sql("select payload is null from events where event_id = ?").param(id)
                .query(Boolean.class).single()).isTrue();
    }

    // ---------------------------------------------------------------- 2-1. 판정 프레임 크기 (crop 좌표)

    @Test
    void frameSizeIsStored() {
        String id = uniqueId();
        EventDTO withSize = fallEvent(id).toBuilder()
                .setFrameWidth(1280)
                .setFrameHeight(720)
                .build();

        assertThat(send(withSize).getAccepted()).isTrue();

        assertThat(jdbc.sql("select frame_width from events where event_id = ?").param(id)
                .query(Integer.class).single()).isEqualTo(1280);
        assertThat(jdbc.sql("select frame_height from events where event_id = ?").param(id)
                .query(Integer.class).single()).isEqualTo(720);
    }

    @Test
    void zeroFrameSizeIsStoredAsNull() {
        String id = uniqueId();   // fallEvent 는 frame_width/height 를 안 채움 = 0 (구 엣지·관측 단절 Ended)

        assertThat(send(fallEvent(id)).getAccepted()).isTrue();

        assertThat(jdbc.sql("select frame_width is null and frame_height is null from events where event_id = ?")
                .param(id).query(Boolean.class).single()).isTrue();
    }

    // ---------------------------------------------------------------- 2-2. 장면의 대상 (V9 event_participants)

    @Test
    void subjectAndCompanionsAreStoredInEdgeOrder() {
        String id = uniqueId();
        EventDTO withScene = fallEvent(id).toBuilder()
                .setClassId(0).setProfileId("unknown-3")
                .setBox(Rect.newBuilder().setX(10).setY(20).setWidth(30).setHeight(40))
                .addPresent(SceneObject.newBuilder().setTrackId(11).setClassId(0).setProfileId("p-mom")
                        .setProfileKnown(true).setBox(Rect.newBuilder().setX(1).setY(2).setWidth(3).setHeight(4)))
                .addPresent(SceneObject.newBuilder().setTrackId(12).setClassId(16))   // 개: box·profile 없음
                .build();

        assertThat(send(withScene).getAccepted()).isTrue();

        List<Map<String, Object>> rows = participants(id);
        assertThat(rows).hasSize(3);
        assertThat(rows.get(0)).containsEntry("ordinal", 0).containsEntry("role", "SUBJECT")
                .containsEntry("camera_id", "cam-test").containsEntry("track_id", 7).containsEntry("class_id", 0)
                .containsEntry("box_x", 10).containsEntry("box_h", 40)
                .containsEntry("profile_id", "unknown-3").containsEntry("profile_known", false);
        assertThat(rows.get(1)).containsEntry("ordinal", 1).containsEntry("role", "COMPANION")
                .containsEntry("track_id", 11).containsEntry("class_id", 0).containsEntry("box_x", 1)
                .containsEntry("box_h", 4).containsEntry("profile_id", "p-mom").containsEntry("profile_known", true);
        assertThat(rows.get(2)).containsEntry("ordinal", 2).containsEntry("role", "COMPANION")
                .containsEntry("track_id", 12).containsEntry("class_id", 16).containsEntry("box_x", null)
                .containsEntry("profile_id", null).containsEntry("profile_known", false);
        // camera·시각은 events 와 같은 값 (복사)
        assertThat(jdbc.sql("""
                        select count(*) from event_participants p join events e using (event_id)
                        where p.event_id = ? and p.camera_id = e.camera_id and p.wall_time = e.wall_time
                        """).param(id).query(Integer.class).single()).isEqualTo(3);
    }

    @Test
    void resentEventKeepsItsParticipantsOnce() {
        String id = uniqueId();
        EventDTO withScene = fallEvent(id).toBuilder()
                .addPresent(SceneObject.newBuilder().setTrackId(11).setClassId(0)).build();

        assertThat(send(withScene).getAccepted()).isTrue();
        assertThat(send(withScene).getAccepted()).isTrue();   // ack 유실 후 재전송

        assertThat(participants(id)).hasSize(2);
    }

    @Test
    void oldEdgeWithoutPresentStoresOnlyTheSubject() {
        String id = uniqueId();

        assertThat(send(fallEvent(id)).getAccepted()).isTrue();

        assertThat(participants(id)).singleElement()
                .satisfies(r -> assertThat(r).containsEntry("role", "SUBJECT").containsEntry("box_x", null)
                        .containsEntry("profile_id", null));
    }

    @Test
    void companionsBeyondTheLimitAreDroppedButTheEventIsAccepted() {
        String id = uniqueId();
        EventDTO.Builder crowded = fallEvent(id).toBuilder();
        for (int i = 0; i < EventMapper.MAX_PRESENT + 1; i++) {
            crowded.addPresent(SceneObject.newBuilder().setTrackId(100 + i).setClassId(0));
        }

        assertThat(send(crowded.build()).getAccepted()).isTrue();

        List<Map<String, Object>> rows = participants(id);
        assertThat(rows).hasSize(1 + EventMapper.MAX_PRESENT);
        assertThat(rows.get(rows.size() - 1)).containsEntry("track_id", 100 + EventMapper.MAX_PRESENT - 1);
    }

    @Test
    void participantsFailureRollsBackTheEvent() {
        // 대상 저장이 실패하면 이벤트도 남지 않는다 (반쪽 저장 없음). 실패 재현: Postgres text 에 못 들어가는 NUL 문자.
        String id = uniqueId();
        EventDTO broken = fallEvent(id).toBuilder()
                .addPresent(SceneObject.newBuilder().setTrackId(11).setClassId(0).setProfileId("bad\u0000id"))
                .build();

        assertThatThrownBy(() -> send(broken)).isInstanceOf(StatusRuntimeException.class);

        assertThat(rowCount(id)).isZero();
        assertThat(participants(id)).isEmpty();
    }

    @Test
    void deletingAnEventDeletesItsParticipants() {
        String id = uniqueId();
        assertThat(send(fallEvent(id).toBuilder()
                .addPresent(SceneObject.newBuilder().setTrackId(11).setClassId(0)).build()).getAccepted()).isTrue();

        jdbc.sql("delete from events where event_id = ?").param(id).update();

        assertThat(participants(id)).isEmpty();
    }

    // ---------------------------------------------------------------- 3. 영구 결함 → INVALID_ARGUMENT

    @Test
    void emptyEventIdIsRejectedAsInvalidArgument() {
        EventDTO noId = fallEvent("").toBuilder().clearEventId().build();

        assertStatus(() -> send(noId), Status.Code.INVALID_ARGUMENT);
    }

    // ---------------------------------------------------------------- 3-1. 본문 camera_id ≠ 인증된 기기 → PERMISSION_DENIED

    /** 계약 1절 4번: 인증은 됐는데 남의 camera_id 를 실은 레코드 — 엣지는 그 레코드만 dead-letter. 저장하지 않는다. */
    @Test
    void eventForAnotherCameraIsPermissionDeniedAndNotStored() {
        String id = uniqueId();
        EventDTO foreign = fallEvent(id).toBuilder().setCameraId("cam-someone-else").build();

        assertStatus(() -> send(foreign), Status.Code.PERMISSION_DENIED);

        assertThat(rowCount(id)).isZero();
    }

    @Test
    void malformedEventIsStillInvalidArgumentBeforeTheCameraCheck() {
        EventDTO noIdForeign = fallEvent("").toBuilder().clearEventId().setCameraId("cam-someone-else").build();

        assertStatus(() -> send(noIdForeign), Status.Code.INVALID_ARGUMENT);   // 형식 검사가 먼저 — 순서 고정
    }

    // ---------------------------------------------------------------- 4. DB 장애 → UNAVAILABLE → 재전송으로 결국 1행

    @Test
    void databaseOutageReturnsUnavailableAndRetryEndsWithOneRow() {
        String id = uniqueId();
        var docker = postgres.getDockerClient();

        // pause = 프로세스 동결. 포트는 유지되지만 응답이 없다 → 네트워크 단절/멈춘 DB 와 같은 상황.
        // (stop 은 재시작 시 매핑 포트가 바뀌어 "복구 후 재전송" 을 검증할 수 없다)
        docker.pauseContainerCmd(postgres.getContainerId()).exec();
        try {
            long t0 = System.nanoTime();
            assertStatus(() -> send(fallEvent(id)), Status.Code.UNAVAILABLE);
            // 무한 대기하지 않았는지 (connection-timeout 1 s 또는 socketTimeout 3 s 안에 끝나야 함)
            assertThat(Duration.ofNanos(System.nanoTime() - t0)).isLessThan(Duration.ofSeconds(8));
        } finally {
            docker.unpauseContainerCmd(postgres.getContainerId()).exec();
        }

        // 엣지 동작 재현: UNAVAILABLE 이면 같은 event_id 로 backoff 재전송
        assertThat(sendWithRetry(fallEvent(id)).getAccepted()).isTrue();

        // 장애 중 INSERT 가 DB 소켓 버퍼에 남아 있다가 unpause 후 커밋됐을 수도 있다
        // (= "서버는 커밋, 엣지는 ack 못 받음"). 그래도 ON CONFLICT 로 결국 1행.
        assertThat(rowCount(id)).isEqualTo(1);
    }

    // ---------------------------------------------------------------- helpers

    private Ack send(EventDTO event) {
        // deadline 을 엣지(2 s)보다 넉넉히: 클라이언트 타임아웃이 아니라 서버가 낸 상태 코드를 검증하려고
        return EdgeEventServiceGrpc.newBlockingStub(channel)
                .withDeadlineAfter(15, TimeUnit.SECONDS)
                .sendMetadata(event);
    }

    private Ack sendWithRetry(EventDTO event) {
        StatusRuntimeException last = null;
        for (int attempt = 0; attempt < 10; attempt++) {
            try {
                return send(event);
            } catch (StatusRuntimeException e) {
                if (e.getStatus().getCode() != Status.Code.UNAVAILABLE) {
                    throw e;
                }
                last = e;
                sleep(Duration.ofMillis(500));
            }
        }
        throw last;
    }

    private static void assertStatus(Runnable call, Status.Code expected) {
        assertThatThrownBy(call::run)
                .isInstanceOfSatisfying(StatusRuntimeException.class,
                        e -> assertThat(e.getStatus().getCode()).isEqualTo(expected));
    }

    private List<Map<String, Object>> participants(String eventId) {
        return jdbc.sql("""
                        select ordinal, role, camera_id, track_id, class_id, box_x, box_y, box_w, box_h,
                               profile_id, profile_known
                        from event_participants where event_id = ? order by ordinal
                        """).param(eventId).query().listOfRows();
    }

    private int rowCount(String eventId) {
        return jdbc.sql("select count(*) from events where event_id = ?").param(eventId)
                .query(Integer.class).single();
    }

    private static EventDTO fallEvent(String eventId) {
        return EventDTO.newBuilder()
                .setEventId(eventId)
                .setCameraId("cam-test")
                .setType(EventType.EVENT_TYPE_FALL)
                .setTrackId(7)
                .setWallTimeUnixMs(1_762_200_000_000L)
                .setFall(FallData.newBuilder().setAspectBefore(2.5f).setAspectAfter(0.6f))
                .build();
    }

    private static String uniqueId() {
        return "test-" + UUID.randomUUID();
    }

    private static int freePort() {
        try (ServerSocket s = new ServerSocket(0)) {
            return s.getLocalPort();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void sleep(Duration d) {
        try {
            Thread.sleep(d.toMillis());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }
}