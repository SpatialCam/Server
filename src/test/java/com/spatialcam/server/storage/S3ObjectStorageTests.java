package com.spatialcam.server.storage;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.testcontainers.containers.GenericContainer;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;

import com.spatialcam.server.S3TestcontainersConfiguration;
import com.spatialcam.server.TestcontainersConfiguration;

/**
 * 오브젝트 스토리지 포트의 읽기·삭제(6-2 대표 프레임 읽기, V12 사진 삭제) — 실제 S3 호환 스토리지.
 * 설정은 ProfileErasureTests 와 같게 둬 테스트 컨텍스트를 함께 쓴다.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.grpc.server.port=0",
        "spatialcam.auth.jwt-secret=dGVzdC1qd3Qtc2VjcmV0LTAxMjM0NTY3ODlhYmNkZWY=",
        "spatialcam.profile.erase-initial-delay-ms=3600000",
        "spatialcam.unknown.snapshot-retry-ms=3600000",
        "spatialcam.s3.timeout=3s"
})
@Import({TestcontainersConfiguration.class, S3TestcontainersConfiguration.class})
class S3ObjectStorageTests {

    @Autowired
    ObjectStorage storage;

    @Autowired
    S3Client s3;

    @Autowired
    S3Presigner presigner;

    @Autowired
    S3Properties props;

    @Autowired
    @Qualifier("s3Container")
    GenericContainer<?> s3Container;

    @Test
    void readReturnsTheBytesAndEmptyForAMissingKey() {
        String key = "keyframes/test-" + UUID.randomUUID() + ".jpg";
        byte[] bytes = {(byte) 0xFF, (byte) 0xD8, 1, 2, 3, (byte) 0xFF, (byte) 0xD9};
        storage.put(key, bytes, "image/jpeg");

        assertThat(storage.read(key)).hasValueSatisfying(b -> assertThat(b).isEqualTo(bytes));
        // 없는 키 = 그 오브젝트 고유(다시 해도 같음) — 일시 장애가 아니다
        assertThat(storage.read("keyframes/missing-" + UUID.randomUUID() + ".jpg")).isEmpty();
    }

    @Test
    void aMissingBucketIsAnOutageNotAMissingObject() {
        // 버킷이 없음 = 설정·볼륨 문제(모든 읽기가 실패) — empty 로 보면 RAG 워커가 대표 프레임을 전부 "없음" 으로 확정한다
        S3Properties absent = new S3Properties(props.endpoint(), props.region(), props.accessKey(), props.secretKey(),
                "absent-" + UUID.randomUUID(), props.timeout(), props.publicEndpoint(), props.downloadUrlTtl(), props.pathStyle());
        ObjectStorage other = new S3ObjectStorage(s3, absent, presigner);

        assertThatThrownBy(() -> other.read("keyframes/x.jpg")).isInstanceOf(ObjectStorageException.class);
        other.delete("keyframes/x.jpg");   // 삭제는 그대로 멱등(지울 대상이 있을 수 없다)
    }

    @Test
    void deleteIsIdempotent() {
        String key = "snapshots/test-" + UUID.randomUUID() + ".jpg";
        storage.put(key, new byte[] {1}, "image/jpeg");

        storage.delete(key);
        storage.delete(key);   // 이미 없어도 성공 — 재시도가 안전하다

        assertThat(storage.read(key)).isEmpty();
    }

    @Test
    void storageOutageIsATransientFailureNotAMissingObject() {
        String key = "keyframes/test-" + UUID.randomUUID() + ".jpg";
        storage.put(key, new byte[] {1}, "image/jpeg");
        var docker = s3Container.getDockerClient();
        docker.pauseContainerCmd(s3Container.getContainerId()).exec();
        try {
            assertThatThrownBy(() -> storage.read(key)).isInstanceOf(ObjectStorageException.class);
            assertThatThrownBy(() -> storage.delete(key)).isInstanceOf(ObjectStorageException.class);
        } finally {
            docker.unpauseContainerCmd(s3Container.getContainerId()).exec();
        }
        assertThat(storage.read(key)).isPresent();
    }
}
