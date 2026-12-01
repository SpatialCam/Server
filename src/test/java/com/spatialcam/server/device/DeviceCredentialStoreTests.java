package com.spatialcam.server.device;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

import com.spatialcam.server.TestcontainersConfiguration;

/**
 * V11 cameras.last_seen_at 과 기기 인증 포트(JdbcCameraStore 구현): 주인 유무와 무관하게 해시를 돌려주고, 마지막 연결 시각은
 * 간격 안이면 다시 쓰지 않는다(조건부 UPDATE — 재시작·여러 인스턴스에서도 쓰기가 몰리지 않게).
 */
@Import(TestcontainersConfiguration.class)
@SpringBootTest(properties = "spring.grpc.server.port=0")
class DeviceCredentialStoreTests {

    static final Instant T0 = Instant.parse("2026-12-01T03:00:00Z");
    static final Duration INTERVAL = Duration.ofSeconds(60);

    @Autowired
    DeviceCredentialStore store;

    @Autowired
    JdbcClient jdbc;

    @Test
    void secretHashIsReturnedForUnclaimedAndClaimedCamerasOnly() {
        String unclaimed = camera("{bcrypt}unclaimed");

        assertThat(store.secretHash(unclaimed)).contains("{bcrypt}unclaimed");   // claim 전 카메라도 인증 대상(결정 D)
        assertThat(store.secretHash("cam-" + UUID.randomUUID())).isEmpty();
        assertThat(lastSeen(unclaimed)).isNull();                                 // 새 컬럼: 한 번도 안 옴 = null
    }

    @Test
    void lastSeenIsWrittenAtMostOncePerInterval() {
        String camera = camera("{bcrypt}x");

        assertThat(store.touchLastSeen(camera, T0, INTERVAL)).isTrue();          // 처음(null)
        assertThat(lastSeen(camera)).isEqualTo(T0);
        assertThat(store.touchLastSeen(camera, T0.plusSeconds(59), INTERVAL)).isFalse();
        assertThat(lastSeen(camera)).isEqualTo(T0);
        assertThat(store.touchLastSeen(camera, T0.plus(INTERVAL), INTERVAL)).isTrue();
        assertThat(lastSeen(camera)).isEqualTo(T0.plus(INTERVAL));
        assertThat(store.touchLastSeen("cam-" + UUID.randomUUID(), T0, INTERVAL)).isFalse();   // 없는 카메라: 아무것도 안 함
    }

    private String camera(String hash) {
        String id = "cam-" + UUID.randomUUID();
        jdbc.sql("insert into cameras (camera_id, secret_hash) values (:id, :hash)")
                .param("id", id).param("hash", hash).update();
        return id;
    }

    private Instant lastSeen(String camera) {
        OffsetDateTime t = jdbc.sql("select last_seen_at from cameras where camera_id = :id").param("id", camera)
                .query((rs, n) -> rs.getObject(1, OffsetDateTime.class)).list().get(0);
        return t == null ? null : t.toInstant();
    }
}
