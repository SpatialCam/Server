package com.spatialcam.server.storage;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.core.exception.SdkClientException;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.CreateBucketRequest;
import software.amazon.awssdk.services.s3.model.NoSuchBucketException;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;

/** AWS 모드와 S3 호환 서버 모드의 차이(버킷 생성, 서명 자격 증명 실패) — 스토리지 없이 SDK 를 대역으로. */
class S3ObjectStorageModeTests {

    private final Logger logger = (Logger) LoggerFactory.getLogger(S3ObjectStorage.class);
    private final ListAppender<ILoggingEvent> logs = new ListAppender<>();

    @BeforeEach
    void captureLogs() {
        logs.start();
        logger.addAppender(logs);
    }

    @AfterEach
    void releaseLogs() {
        logger.detachAppender(logs);
    }

    private List<ILoggingEvent> logsAtOrAbove(Level level) {
        return logs.list.stream().filter(e -> e.getLevel().isGreaterOrEqual(level)).toList();
    }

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

    @Test
    void afterASigningFailureLinksFailFastForThirtySeconds() {
        // IMDS 무응답이면 서명 한 번이 SDK timeout 만큼 걸린다 — 실패 뒤 30 s 는 공급자를 부르지 않고 바로 실패
        AtomicLong now = new AtomicLong(1_000_000);
        AtomicInteger calls = new AtomicInteger();
        AtomicBoolean roleAttached = new AtomicBoolean(false);
        try (S3Presigner presigner = S3Presigner.builder().region(Region.AP_NORTHEAST_2)
                .credentialsProvider(() -> {
                    calls.incrementAndGet();
                    if (!roleAttached.get()) {
                        throw SdkClientException.create("Unable to load credentials from any of the providers");
                    }
                    return AwsBasicCredentials.create("ASIATESTKEY", "test-secret");
                }).build()) {
            ObjectStorage storage = new S3ObjectStorage(mock(S3Client.class), aws(), presigner, now::get);

            assertThatThrownBy(() -> storage.downloadUrl("clips/a.mp4")).isInstanceOf(ObjectStorageException.class);
            int afterFirst = calls.get();
            assertThat(afterFirst).isPositive();

            for (int i = 0; i < 60; i++) {   // 피드 20건 × 링크 3개
                assertThatThrownBy(() -> storage.downloadUrl("clips/b.mp4")).isInstanceOf(ObjectStorageException.class);
            }
            now.addAndGet(S3ObjectStorage.PRESIGN_BACKOFF_MS - 1);
            assertThatThrownBy(() -> storage.downloadUrl("clips/c.mp4")).isInstanceOf(ObjectStorageException.class);
            assertThat(calls.get()).isEqualTo(afterFirst);

            // 창이 지나면 다시 시도 — 역할이 붙었으면 링크가 돌아온다
            roleAttached.set(true);
            now.addAndGet(1);
            assertThat(storage.downloadUrl("clips/d.mp4")).contains("X-Amz-Credential=ASIATESTKEY");
            assertThat(calls.get()).isGreaterThan(afterFirst);
        }
    }

    @Test
    void signingFailuresLogAtMostOncePerMinuteAndAsErrorsOnAws() {
        AtomicLong now = new AtomicLong(1_000_000);
        try (S3Presigner presigner = S3Presigner.builder().region(Region.AP_NORTHEAST_2)
                .credentialsProvider(() -> {
                    throw SdkClientException.create("Unable to load credentials from any of the providers");
                }).build()) {
            ObjectStorage storage = new S3ObjectStorage(mock(S3Client.class), aws(), presigner, now::get);

            for (long t : new long[] {0, 1_000, 31_000, 59_000, 61_000, 92_000}) {
                now.set(1_000_000 + t);
                assertThatThrownBy(() -> storage.downloadUrl("clips/a.mp4")).isInstanceOf(ObjectStorageException.class);
            }
        }
        // 실제 시도는 0·31·61·92 s, 로그는 0 s 와 61 s 두 줄
        List<ILoggingEvent> lines = logsAtOrAbove(Level.WARN);
        assertThat(lines).hasSize(2).allMatch(e -> e.getLevel() == Level.ERROR)
                .allMatch(e -> e.getFormattedMessage().contains("cannot sign object storage links (AWS S3 ap-northeast-2)"));
    }

    @Test
    void aMissingAwsBucketAtStartupIsAnErrorThatNamesTheSettings() {
        new S3ObjectStorage(missingBucket(), aws(), mock(S3Presigner.class)).warmUp();

        List<ILoggingEvent> lines = logsAtOrAbove(Level.WARN);
        assertThat(lines).hasSize(1);
        assertThat(lines.get(0).getLevel()).isEqualTo(Level.ERROR);
        assertThat(lines.get(0).getFormattedMessage()).contains("AWS S3 ap-northeast-2").contains("clips-bucket")
                .contains("S3_BUCKET").contains("S3_REGION").doesNotContain("retried by edge");
    }

    @Test
    @SuppressWarnings("unchecked")
    void anUnreachableStoreAtStartupIsAWarningWithTheCause() {
        S3Client s3 = mock(S3Client.class);
        when(s3.headBucket(any(Consumer.class))).thenThrow(SdkClientException.create("Connection refused"));

        new S3ObjectStorage(s3, minio(), mock(S3Presigner.class)).warmUp();

        List<ILoggingEvent> lines = logsAtOrAbove(Level.WARN);
        assertThat(lines).hasSize(1);
        assertThat(lines.get(0).getLevel()).isEqualTo(Level.WARN);
        assertThat(lines.get(0).getFormattedMessage()).contains("http://localhost:9000")
                .contains("bucket check failed: clips-bucket").contains("Connection refused");
    }
}
