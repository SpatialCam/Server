package com.spatialcam.server.storage;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.checksums.RequestChecksumCalculation;
import software.amazon.awssdk.core.checksums.ResponseChecksumValidation;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3Configuration;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;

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

    /**
     * presigned URL 서명기. S3Client 와 따로 두는 이유: 서명에 <b>호스트가 포함</b>된다.
     * 서버용 주소(localhost:9000)로 서명한 URL 의 호스트만 바꿔 치기하면 서명이 깨진다 →
     * 브라우저가 접속할 주소(public endpoint)로 처음부터 서명한다. 서명은 로컬 계산이라 스토리지에 접속하지 않는다.
     */
    @Bean
    S3Presigner s3Presigner(S3Properties props) {
        return S3Presigner.builder()
                .endpointOverride(props.effectivePublicEndpoint())
                .region(Region.of(props.region()))
                .credentialsProvider(StaticCredentialsProvider.create(
                        AwsBasicCredentials.create(props.accessKey(), props.secretKey())))
                .serviceConfiguration(S3Configuration.builder().pathStyleAccessEnabled(true).build()).build();
    }
}