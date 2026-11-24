package com.spatialcam.server.storage;

import java.net.URI;
import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * S3 호환 스토리지 접속 설정 ({@code spatialcam.s3.*}).
 *
 * @param endpoint  S3 API 주소 (로컬 MinIO: http://localhost:9000)
 * @param region    서명용 리전. S3 호환 서버는 대부분 무시하지만 SDK 가 요구한다
 * @param timeout   요청 1건 상한 (SDK 내부 재시도 포함)
 * @param publicEndpoint    브라우저가 presigend URL로 접속할 주소. 비면 endpoint와 같음
 *                          서버가 보는 주소(endpoint)와 다를 수 있다
 * @param downloadUrlTtl    presigned URL 유효 시간
 */
@ConfigurationProperties("spatialcam.s3")
public record S3Properties(
        URI endpoint,
        @DefaultValue("us-east-1") String region,
        String accessKey,
        String secretKey,
        @DefaultValue("spatialcam") String bucket,
        @DefaultValue("8s") Duration timeout,
        URI publicEndpoint,
        @DefaultValue("10m") Duration downloadUrlTtl) {

    /** presigned URL 에 넣을 주소: public-endpoint가 설정돼 있으면 그것, 아니면 endpoint */
    public URI effectivePublicEndpoint() {
        return publicEndpoint == null || publicEndpoint.toString().isBlank() ? endpoint : publicEndpoint;
    }
}