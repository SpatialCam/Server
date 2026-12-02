package com.spatialcam.server.storage;

import java.net.URI;
import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * S3 호환 스토리지 접속 설정 ({@code spatialcam.s3.*}). 두 가지 모드:
 * <ul>
 *   <li><b>S3 호환 서버</b>(로컬 MinIO): {@code endpoint} 를 준다. 정적 키(access-key + secret-key), path-style 기본.</li>
 *   <li><b>AWS S3</b>: {@code endpoint} 를 비운다 → SDK 가 리전 기본 엔드포인트를 쓴다. 자격 증명은 <b>인스턴스 역할만</b>
 *       (SDK 기본 공급자 체인 — EC2 인스턴스 프로필, IMDSv2). 이 모드에서 access-key·secret-key 가 있으면 기동 실패: 운영에
 *       장기 정적 키(특히 로컬 MinIO 기본 키)가 들어가는 실수를 막는다. 노트북에서 실제 AWS 로 시험할 때는 표준 AWS 환경 변수
 *       (AWS_PROFILE 등)를 쓰면 기본 공급자 체인이 읽는다.</li>
 * </ul>
 * 키는 둘 다 있거나 둘 다 없어야 한다(한쪽만 있으면 기동 실패). 빈 문자열은 "없음" 이다 — 환경 변수를 빈 값으로 주면
 * ({@code S3_ENDPOINT=}) properties 의 기본값 대신 빈 값이 들어간다.
 *
 * @param endpoint        S3 API 주소 (로컬 MinIO: http://localhost:9000). 비우면 AWS 리전 기본 엔드포인트
 * @param region          서명용 리전. AWS 모드에서는 <b>필수</b>(버킷 리전 — 빠지면 다른 리전 호스트로 서명돼 요청·링크·CSP 가 모두
 *                        틀린다, 그래서 기본값으로 메우지 않고 기동 실패). endpoint 가 있으면 비어도 us-east-1(S3 호환 서버는 대부분 무시)
 * @param timeout         요청 1건 상한 (SDK 내부 재시도 포함)
 * @param publicEndpoint  브라우저가 presigned URL 로 접속할 주소. 비면 endpoint 와 같음(AWS 모드에서는 SDK 기본 호스트)
 * @param downloadUrlTtl  presigned URL 유효 시간. 역할의 임시 자격 증명으로 서명하면 실제 유효 시간은
 *                        min(이 값, 자격 증명 남은 수명) — 링크가 더 일찍 끊길 수 있다(화면은 만료 시 목록을 다시 받는다)
 * @param pathStyle       {@code http://host/<버킷>/<키>} 형식 여부. 비우면 endpoint 가 있을 때 true(로컬 DNS 가 가상 호스트를
 *                        풀지 못한다), AWS 모드에서 false(가상 호스트 {@code <버킷>.s3.<리전>.amazonaws.com})
 */
@ConfigurationProperties("spatialcam.s3")
public record S3Properties(
        URI endpoint,
        String region,
        String accessKey,
        String secretKey,
        @DefaultValue("spatialcam") String bucket,
        @DefaultValue("8s") Duration timeout,
        URI publicEndpoint,
        @DefaultValue("10m") Duration downloadUrlTtl,
        Boolean pathStyle) {

    public S3Properties {
        endpoint = blankToNull(endpoint);
        publicEndpoint = blankToNull(publicEndpoint);
        accessKey = blankToNull(accessKey);
        secretKey = blankToNull(secretKey);
        if ((accessKey == null) != (secretKey == null)) {
            throw new IllegalArgumentException(
                    "spatialcam.s3.access-key and secret-key must be set together (both, or neither for the default credentials)");
        }
        if (endpoint == null && accessKey != null) {
            throw new IllegalArgumentException("spatialcam.s3.endpoint is empty (AWS S3): use the instance role and leave "
                    + "spatialcam.s3.access-key and secret-key empty (static keys are for S3-compatible endpoints)");
        }
        region = blankToNull(region);
        if (region == null) {
            if (endpoint == null) {
                throw new IllegalArgumentException("spatialcam.s3.region (S3_REGION) is required for AWS S3: "
                        + "set it to the bucket's region");
            }
            region = DEFAULT_COMPATIBLE_REGION;
        }
    }

    /** S3 호환 서버(endpoint 있음)에서 region 을 비웠을 때의 서명 리전. */
    static final String DEFAULT_COMPATIBLE_REGION = "us-east-1";

    /** 비밀 키는 가린다(설정 객체가 로그·오류 메시지에 찍혀도 새지 않게). */
    @Override
    public String toString() {
        return "S3Properties[endpoint=" + endpoint + ", region=" + region + ", accessKey=" + accessKey
                + ", secretKey=" + (secretKey == null ? null : "***") + ", bucket=" + bucket + ", timeout=" + timeout
                + ", publicEndpoint=" + publicEndpoint + ", downloadUrlTtl=" + downloadUrlTtl + ", pathStyle=" + pathStyle + "]";
    }

    /** endpoint 가 비어 있다 = AWS S3(리전 기본 엔드포인트). */
    public boolean awsRegionalEndpoint() {
        return endpoint == null;
    }

    /** 정적 키를 쓴다(아니면 SDK 기본 공급자 체인). */
    public boolean staticCredentials() {
        return accessKey != null;
    }

    public boolean usesPathStyle() {
        return pathStyle != null ? pathStyle : !awsRegionalEndpoint();
    }

    /**
     * presigner 의 endpointOverride: public-endpoint 가 있으면 그것, 아니면 endpoint. 둘 다 없으면(AWS) null — SDK 기본 호스트로 서명.
     */
    public URI effectivePublicEndpoint() {
        return publicEndpoint != null ? publicEndpoint : endpoint;
    }

    private static URI blankToNull(URI uri) {
        return uri == null || uri.toString().isBlank() ? null : uri;
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s;
    }
}
