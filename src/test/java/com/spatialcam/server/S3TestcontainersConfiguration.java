package com.spatialcam.server;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.test.context.DynamicPropertyRegistrar;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.DockerImageName;

/**
 * 테스트용 S3 호환 스토리지 (MinIO, Chainguard 빌드).
 *
 * <p>공식 minio/minio 이미지는 2026-09 Docker Hub 에서 삭제됐다 → Testcontainers 의 MinIOContainer 대신
 * GenericContainer 로 직접 띄운다. 서버 코드는 S3 API 만 쓰므로 이미지를 바꿔도 테스트 코드는 그대로.
 */
@TestConfiguration(proxyBeanMethods = false)
public class S3TestcontainersConfiguration {

    static final String IMAGE = "cgr.dev/chainguard/minio:latest";
    static final String ACCESS_KEY = "test-access";
    static final String SECRET_KEY = "test-secret-key";   // MinIO 는 8자 이상 요구
    static final int S3_PORT = 9000;

    @Bean
    GenericContainer<?> s3Container() {
        return new GenericContainer<>(DockerImageName.parse(IMAGE))
                .withEnv("MINIO_ROOT_USER", ACCESS_KEY)
                .withEnv("MINIO_ROOT_PASSWORD", SECRET_KEY)
                // Chainguard 이미지는 entrypoint = minio, 비 root(65532) 실행 → 쓰기 가능한 /tmp 아래에 데이터
                .withCommand("server", "/tmp/minio-data", "--address", ":" + S3_PORT)
                .withExposedPorts(S3_PORT)
                .waitingFor(Wait.forHttp("/minio/health/live").forPort(S3_PORT).forStatusCode(200));
    }

    @Bean
    DynamicPropertyRegistrar s3Properties(@Qualifier("s3Container") GenericContainer<?> s3) {
        return registry -> {
            registry.add("spatialcam.s3.endpoint",
                    () -> "http://" + s3.getHost() + ":" + s3.getMappedPort(S3_PORT));
            registry.add("spatialcam.s3.access-key", () -> ACCESS_KEY);
            registry.add("spatialcam.s3.secret-key", () -> SECRET_KEY);
        };
    }
}