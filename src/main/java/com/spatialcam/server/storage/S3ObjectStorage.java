package com.spatialcam.server.storage;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.BucketAlreadyOwnedByYouException;
import software.amazon.awssdk.services.s3.model.NoSuchBucketException;
import software.amazon.awssdk.services.s3.model.NoSuchKeyException;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;
import software.amazon.awssdk.services.s3.presigner.model.GetObjectPresignRequest;

import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicLong;
import java.util.Optional;

/**
 * S3 API 구현. MinIO / SeaweedFS / Garage / AWS S3 어디에 붙어도 같은 코드.
 *
 * <p>버킷은 처음 쓸 때 확인한다. S3 호환 서버(로컬 MinIO)는 없으면 만들고, <b>AWS S3 는 만들지 않는다</b> — 버킷은 배포 때
 * 공개 차단·암호화·수명 규칙을 갖춰 미리 만든다. 이름 오타로 설정 없는 새 버킷이 생기지 않게 실패로 둔다(역할에도 CreateBucket
 * 권한이 없다). 기동 시점에 스토리지가 없어도 서버는 뜬다(메타데이터 수신은 스토리지와 무관해야 하므로) — 그 동안의 클립은
 * UNAVAILABLE 로 엣지에 남는다.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class S3ObjectStorage implements ObjectStorage {

    private final S3Client s3;
    private final S3Properties props;
    private final S3Presigner presigner;

    private volatile boolean bucketReady;
    /** presign 실패 WARN 의 마지막 시각(ms) — 피드 한 번에 항목 수만큼 실패하므로 분당 1줄로 줄인다. */
    private final AtomicLong lastPresignWarn = new AtomicLong();

    @EventListener(ApplicationReadyEvent.class)
    void warmUp() {
        try {
            ensureBucket();
        } catch (ObjectStorageException e) {
            log.warn("object storage not reachable at startup ({}); clips will be retried by edge: {}",
                    where(), e.getCause() == null ? e.getMessage() : e.getCause().getMessage());
        }
    }

    @Override
    public void put(String key, Path file, String contentType) {
        ensureBucket();
        try {
            s3.putObject(request(key, contentType), RequestBody.fromFile(file));
        } catch (SdkException e) {
            throw new ObjectStorageException("put failed: " + key, e);
        }
    }

    @Override
    public void put(String key, byte[] bytes, String contentType) {
        ensureBucket();
        try {
            s3.putObject(request(key, contentType), RequestBody.fromBytes(bytes));
        } catch (SdkException e) {
            throw new ObjectStorageException("put failed: " + key, e);
        }
    }

    /**
     * 없는 key = empty(그 오브젝트 고유 — 다시 해도 같음). 버킷이 없음은 오브젝트 하나의 문제가 아니라 설정·볼륨 문제(모든 읽기가
     * 같이 실패) → 일시 장애로 올린다 — empty 로 보면 호출한 쪽이 대표 프레임을 전부 "없음" 으로 확정해 버린다.
     * 그 밖의 SDK 오류(연결·timeout·5xx)도 일시 장애.
     */
    @Override
    public Optional<byte[]> read(String key) {
        try {
            return Optional.of(s3.getObjectAsBytes(b -> b.bucket(props.bucket()).key(key)).asByteArray());
        } catch (NoSuchKeyException e) {
            return Optional.empty();
        } catch (SdkException e) {
            throw new ObjectStorageException("read failed: " + key, e);
        }
    }

    /** S3 DeleteObject 는 없는 key 에도 204 — 멱등. 버킷이 없으면 지울 것도 없다(NoSuchBucket 도 성공으로). */
    @Override
    public void delete(String key) {
        try {
            s3.deleteObject(b -> b.bucket(props.bucket()).key(key));
        } catch (NoSuchBucketException e) {
            // 지울 대상이 있을 수 없다
        } catch (SdkException e) {
            throw new ObjectStorageException("delete failed: " + key, e);
        }
    }

    /**
     * 서명은 로컬 계산이지만 자격 증명이 필요하다 — AWS 모드에서는 인스턴스 역할 자격 증명을 (처음·갱신 때) IMDS 에서 받는다. 역할이
     * 없거나 IMDS 에 닿지 않으면(hop limit 1 등) 여기서 실패한다 → ObjectStorageException. 피드·프로필은 그 링크만 비우고 목록은
     * 그대로 준다.
     */
    @Override
    public String downloadUrl(String key) {
        try {
            return presigner.presignGetObject(GetObjectPresignRequest.builder()
                            .signatureDuration(props.downloadUrlTtl())
                            .getObjectRequest(b -> b.bucket(props.bucket()).key(key))
                            .build())
                    .url().toString();
        } catch (SdkException e) {
            long now = System.currentTimeMillis();
            long last = lastPresignWarn.get();
            if (now - last >= 60_000 && lastPresignWarn.compareAndSet(last, now)) {
                log.warn("cannot sign object storage links ({}): {}", where(), e.getMessage());
            }
            throw new ObjectStorageException("presign failed", e);
        }
    }

    private PutObjectRequest request(String key, String contentType) {
        return PutObjectRequest.builder()
                .bucket(props.bucket())
                .key(key)
                .contentType(contentType)   // presigned URL 로 내려받을 때 브라우저가 이 타입으로 재생
                .build();
    }

    private void ensureBucket() {
        if (bucketReady) {
            return;
        }
        try {
            try {
                s3.headBucket(b -> b.bucket(props.bucket()));
            } catch (NoSuchBucketException e) {
                if (props.awsRegionalEndpoint()) {
                    throw new ObjectStorageException("bucket does not exist: " + props.bucket()
                            + " (AWS S3 buckets are created at deployment, not by the server)", e);
                }
                s3.createBucket(b -> b.bucket(props.bucket()));
                log.info("created bucket '{}'", props.bucket());
            }
            bucketReady = true;
        } catch (BucketAlreadyOwnedByYouException e) {
            bucketReady = true;   // 동시에 다른 요청이 먼저 만듦
        } catch (ObjectStorageException e) {
            throw e;
        } catch (SdkException e) {
            throw new ObjectStorageException("bucket check failed: " + props.bucket(), e);
        }
    }

    /** 로그용 스토리지 위치(비밀값 없음). */
    private String where() {
        return props.awsRegionalEndpoint() ? "AWS S3 " + props.region() : String.valueOf(props.endpoint());
    }
}
