package com.spatialcam.server.storage;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.net.URI;
import java.time.Duration;
import java.util.function.Consumer;

import org.junit.jupiter.api.Test;

import software.amazon.awssdk.core.exception.SdkClientException;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.CreateBucketRequest;
import software.amazon.awssdk.services.s3.model.NoSuchBucketException;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;

/** AWS 모드와 S3 호환 서버 모드의 차이(버킷 생성, 서명 자격 증명 실패) — 스토리지 없이 SDK 를 대역으로. */
class S3ObjectStorageModeTests {

    private static S3Properties aws() {
        return new S3Properties(null, "ap-northeast-2", null, null, "clips-bucket", Duration.ofSeconds(8), null,
                Duration.ofMinutes(10), null);
    }

    private static S3Properties minio() {
        return new S3Properties(URI.create("http://localhost:9000"), null, "dev-access", "dev-secret-key", "clips-bucket",
                Duration.ofSeconds(8), null, Duration.ofMinutes(10), null);
    }

    @SuppressWarnings("unchecked")
    private static S3Client missingBucket() {
        S3Client s3 = mock(S3Client.class);
        when(s3.headBucket(any(Consumer.class))).thenThrow(NoSuchBucketException.builder().message("no bucket").build());
        return s3;
    }

    @Test
    @SuppressWarnings("unchecked")
    void awsModeDoesNotCreateAMissingBucket() {
        // 버킷 이름 오타가 공개 차단·암호화 설정 없는 새 버킷을 만들지 않게 — 실패로 둔다
        S3Client s3 = missingBucket();
        ObjectStorage storage = new S3ObjectStorage(s3, aws(), mock(S3Presigner.class));

        assertThatThrownBy(() -> storage.put("clips/a.mp4", new byte[] {1}, "video/mp4"))
                .isInstanceOf(ObjectStorageException.class).hasMessageContaining("does not exist");
        verify(s3, never()).createBucket(any(Consumer.class));
        verify(s3, never()).createBucket(any(CreateBucketRequest.class));
    }

    @Test
    @SuppressWarnings("unchecked")
    void minioModeStillCreatesTheBucket() {
        S3Client s3 = missingBucket();
        ObjectStorage storage = new S3ObjectStorage(s3, minio(), mock(S3Presigner.class));

        storage.put("clips/a.mp4", new byte[] {1}, "video/mp4");

        verify(s3).createBucket(any(Consumer.class));
    }

    @Test
    void aSigningCredentialFailureIsAnObjectStorageException() {
        // 역할이 없거나 IMDS 에 닿지 않음(hop limit 1 등) — 기본 공급자 체인이 서명 시점에 던지는 것과 같은 예외
        try (S3Presigner presigner = S3Presigner.builder().region(Region.AP_NORTHEAST_2)
                .credentialsProvider(() -> {
                    throw SdkClientException.create("Unable to load credentials from any of the providers");
                }).build()) {
            ObjectStorage storage = new S3ObjectStorage(mock(S3Client.class), aws(), presigner);

            assertThatThrownBy(() -> storage.downloadUrl("clips/a.mp4")).isInstanceOf(ObjectStorageException.class)
                    .hasCauseInstanceOf(SdkClientException.class);
            assertThatThrownBy(() -> storage.downloadUrl("clips/b.mp4")).isInstanceOf(ObjectStorageException.class);
        }
    }
}
