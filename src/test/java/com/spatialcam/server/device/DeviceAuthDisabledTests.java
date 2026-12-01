package com.spatialcam.server.device;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.ServerSocket;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import com.spatialcam.edge.event.v1.EdgeEventServiceGrpc;
import com.spatialcam.edge.event.v1.EventDTO;
import com.spatialcam.edge.event.v1.EventType;
import com.spatialcam.edge.event.v1.FallData;
import com.spatialcam.server.TestcontainersConfiguration;

import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;

/**
 * 개발용 인증 끔(사용자 결정 E)의 실제 기동: loopback bind 면 뜨고(기동 후 listen socket 검사 통과), 자격 증명 없는 엣지(옛 빌드)의
 * 이벤트를 받는다. 출고되지 않은 camera_id 도 받는다 — 그래서 loopback 에서만 허용한다.
 */
@SpringBootTest(properties = {
        "spatialcam.grpc.device-auth.enabled=false",
        "spring.grpc.server.address=127.0.0.1"
})
@Import(TestcontainersConfiguration.class)
class DeviceAuthDisabledTests {

    private static final int GRPC_PORT = freePort();

    @DynamicPropertySource
    static void grpcPort(DynamicPropertyRegistry registry) {
        registry.add("spring.grpc.server.port", () -> GRPC_PORT);
    }

    @Autowired
    JdbcClient jdbc;

    @Test
    void startsOnLoopbackAndAcceptsEdgesWithoutCredentials() throws Exception {
        String id = "e-" + UUID.randomUUID();
        ManagedChannel channel = ManagedChannelBuilder.forAddress("127.0.0.1", GRPC_PORT).usePlaintext().build();
        try {
            assertThat(EdgeEventServiceGrpc.newBlockingStub(channel).withDeadlineAfter(10, TimeUnit.SECONDS)
                    .sendMetadata(EventDTO.newBuilder().setEventId(id).setCameraId("cam-never-provisioned-" + id)
                            .setType(EventType.EVENT_TYPE_FALL).setTrackId(1).setWallTimeUnixMs(1_762_200_000_000L)
                            .setFall(FallData.newBuilder().setAspectAfter(0.5f)).build())
                    .getAccepted()).isTrue();
        } finally {
            channel.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
        }
        assertThat(jdbc.sql("select count(*) from events where event_id = :id").param("id", id)
                .query(Integer.class).single()).isEqualTo(1);
    }

    private static int freePort() {
        try (ServerSocket s = new ServerSocket(0)) {
            return s.getLocalPort();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }
}
