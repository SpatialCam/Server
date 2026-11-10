package com.spatialcam.server.storage;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.checksums.RequestChecksumCalculation;
import software.amazon.awssdk.core.checksums.ResponseChecksumValidation;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;

@Configuration(proxyBeanMethods = false)
public class S3Config {

    @Bean
    S3Client s3Client(S3Properties props) {
        return S3Client.builder()
                .endpointOverride(props.endpoint())
                .region(Region.of(props.region()))
                .credentialsProvider(StaticCredentialsProvider.create(
                        AwsBasicCredentials.create(props.accessKey(), props.secretKey())))
                // http://host:9000/<bucket>/<key> 형식. 가상 호스트(<bucket>.host)는 로컬 DNS 가 풀지 못한다
                .forcePathStyle(true)
                // SDK 2.30+ 는 기본으로 CRC 체크섬 헤더를 붙이는데, 일부 S3 호환 서버가 이를 거부한다.
                // S3 API 가 요구할 때만 계산 → 어떤 S3 호환 백엔드로 바꿔도 동작
                .requestChecksumCalculation(RequestChecksumCalculation.WHEN_REQUIRED)
                .responseChecksumValidation(ResponseChecksumValidation.WHEN_REQUIRED)
                // 무응답 스토리지에서 요청 스레드가 기본값(사실상 무제한)만큼 묶이지 않게
                .overrideConfiguration(o -> o.apiCallTimeout(props.timeout()))
                .build();
    }
}