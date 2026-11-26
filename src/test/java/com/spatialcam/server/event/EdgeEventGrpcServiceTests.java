package com.spatialcam.server.event;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.net.ServerSocket;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.postgresql.PostgreSQLContainer;

import com.spatialcam.edge.event.v1.Ack;
import com.spatialcam.edge.event.v1.EdgeEventServiceGrpc;
import com.spatialcam.edge.event.v1.EventDTO;
import com.spatialcam.edge.event.v1.EventType;
import com.spatialcam.edge.event.v1.FallData;
import com.spatialcam.server.TestcontainersConfiguration;

import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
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
    PostgreSQLContainer postgres;

    private ManagedChannel channel;

    @BeforeEach
    void openChannel() {
        channel = ManagedChannelBuilder.forAddress("localhost", GRPC_PORT).usePlaintext().build();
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

    // ---------------------------------------------------------------- 3. 영구 결함 → INVALID_ARGUMENT

    @Test
    void emptyEventIdIsRejectedAsInvalidArgument() {
        EventDTO noId = fallEvent("").toBuilder().clearEventId().build();

        assertStatus(() -> send(noId), Status.Code.INVALID_ARGUMENT);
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