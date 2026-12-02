package com.spatialcam.server.storage;

import java.net.URI;
import java.net.URISyntaxException;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.AwsCredentialsProvider;
import software.amazon.awssdk.auth.credentials.DefaultCredentialsProvider;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.checksums.RequestChecksumCalculation;
import software.amazon.awssdk.core.checksums.ResponseChecksumValidation;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3ClientBuilder;
import software.amazon.awssdk.services.s3.S3Configuration;
import software.amazon.awssdk.services.s3.S3Utilities;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;

/**
 * S3 클라이언트·서명기. 모드(로컬 MinIO / AWS S3)와 자격 증명 선택 규칙은 {@link S3Properties}.
 *
 * <p>자격 증명 공급자는 빈 하나를 S3Client 와 S3Presigner 가 같이 쓴다 — 인스턴스 역할의 임시 자격 증명 캐시·갱신이 한 곳.
 * 기본 공급자 체인은 빈을 만들 때가 아니라 첫 요청 때 자격 증명을 찾는다. 첫 요청은 기동 직후 warmUp 의 HeadBucket 이라
 * 역할이 없거나 IMDS 에 닿지 않으면 그때 WARN 이 남는다(기동은 계속된다).
 */
@Configuration(proxyBeanMethods = false)
public class S3Config {

    private static final Logger log = LoggerFactory.getLogger(S3Config.class);

    /** 정적 키(로컬 MinIO) 또는 SDK 기본 공급자 체인(EC2 인스턴스 프로필). 기본 체인은 컨텍스트 종료 때 close 된다. */
    @Bean
    AwsCredentialsProvider s3Credentials(S3Properties props) {
        log.info("object storage: {} region={} bucket='{}' credentials={} path-style={}",
                props.awsRegionalEndpoint() ? "AWS S3 regional endpoint" : "endpoint " + origin(props.endpoint()),
                props.region(), props.bucket(), props.staticCredentials() ? "static keys" : "default provider chain",
                props.usesPathStyle());
        return credentials(props);
    }

    static AwsCredentialsProvider credentials(S3Properties props) {
        return props.staticCredentials()
                ? StaticCredentialsProvider.create(AwsBasicCredentials.create(props.accessKey(), props.secretKey()))
                : DefaultCredentialsProvider.builder().build();
    }

    @Bean
    S3Client s3Client(S3Properties props, AwsCredentialsProvider s3Credentials) {
        S3ClientBuilder b = S3Client.builder()
                .region(Region.of(props.region()))
                .credentialsProvider(s3Credentials)
                // MinIO: http://host:9000/<bucket>/<key> — 가상 호스트(<bucket>.host)는 로컬 DNS 가 풀지 못한다. AWS: 가상 호스트
                .forcePathStyle(props.usesPathStyle())
                // SDK 2.30+ 는 기본으로 CRC 체크섬 헤더를 붙이는데, 일부 S3 호환 서버가 이를 거부한다.
                // S3 API 가 요구할 때만 계산 → 어떤 S3 호환 백엔드로 바꿔도 동작(AWS S3 에서도 유효한 설정)
                .requestChecksumCalculation(RequestChecksumCalculation.WHEN_REQUIRED)
                .responseChecksumValidation(ResponseChecksumValidation.WHEN_REQUIRED)
                // 무응답 스토리지에서 요청 스레드가 기본값(사실상 무제한)만큼 묶이지 않게
                .overrideConfiguration(o -> o.apiCallTimeout(props.timeout()));
        if (!props.awsRegionalEndpoint()) {
            b.endpointOverride(props.endpoint());
        }
        return b.build();
    }

    /**
     * presigned URL 서명기. S3Client 와 따로 두는 이유: 서명에 <b>호스트가 포함</b>된다.
     * 서버용 주소(localhost:9000)로 서명한 URL 의 호스트만 바꿔 치기하면 서명이 깨진다 →
     * 브라우저가 접속할 주소(public endpoint)로 처음부터 서명한다. 서명은 로컬 계산이라 스토리지에 접속하지 않는다.
     * 역할의 임시 자격 증명으로 서명하면 URL 에 X-Amz-Security-Token 이 들어간다.
     */
    @Bean
    S3Presigner s3Presigner(S3Properties props, AwsCredentialsProvider s3Credentials) {
        S3Presigner.Builder b = S3Presigner.builder()
                .region(Region.of(props.region()))
                .credentialsProvider(s3Credentials)
                .serviceConfiguration(S3Configuration.builder().pathStyleAccessEnabled(props.usesPathStyle()).build());
        URI publicEndpoint = props.effectivePublicEndpoint();
        if (publicEndpoint != null) {
            b.endpointOverride(publicEndpoint);
        }
        return b.build();
    }

    /**
     * 브라우저가 presigned URL 로 접속할 출처(CSP img-src·media-src). 서명기와 같은 엔드포인트 규칙(SDK 의 S3Utilities)으로 계산한다 —
     * AWS 모드에서는 {@code https://<버킷>.s3.<리전>.amazonaws.com}. 자격 증명은 쓰지 않는다.
     */
    public static URI browserOrigin(S3Properties props) {
        S3Utilities.Builder b = S3Utilities.builder()
                .region(Region.of(props.region()))
                .s3Configuration(S3Configuration.builder().pathStyleAccessEnabled(props.usesPathStyle()).build());
        URI publicEndpoint = props.effectivePublicEndpoint();
        if (publicEndpoint != null) {
            b.endpoint(publicEndpoint);
        }
        try {
            URI url = b.build().getUrl(r -> r.bucket(props.bucket()).key("k")).toURI();
            return origin(url);
        } catch (URISyntaxException e) {
            throw new IllegalStateException("cannot compute the object storage origin", e);
        }
    }

    private static URI origin(URI uri) {
        return URI.create(uri.getScheme() + "://" + uri.getHost() + (uri.getPort() == -1 ? "" : ":" + uri.getPort()));
    }
}
