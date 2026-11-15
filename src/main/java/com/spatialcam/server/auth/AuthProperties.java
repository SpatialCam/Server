package com.spatialcam.server.auth;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * REST API 인증 설정 ({@code spatialcam.auth.*}).
 *
 * @param jwtSecret     HS256 키 (base64, 디코딩 후 32바이트 이상). 비면 기동마다 임의 생성
 * @param tokenTtl      액세스 토큰 유효 시간
 * @param issuer        토큰 iss 클레임 — 검증 시 일치해야 한다
 * @param adminUsername 초기 관리자 이름 (사용자가 0명일 때만 생성)
 * @param adminPassword 초기 관리자 비밀번호. 비면 임의 생성해 로그에 한 번 출력
 */
@ConfigurationProperties("spatialcam.auth")
public record AuthProperties(
        String jwtSecret,
        @DefaultValue("8h") Duration tokenTtl,
        @DefaultValue("spatialcam-server") String issuer,
        @DefaultValue("admin") String adminUsername,
        String adminPassword) {
}