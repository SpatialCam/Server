package com.spatialcam.server.auth;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * REST API 인증 설정 ({@code spatialcam.auth.*}).
 *
 * @param jwtSecret     HS256 키 (base64, 디코딩 후 32바이트 이상). 비면 기동마다 임의 생성
 * @param tokenTtl      액세스 토큰 유효 시간 (인증 쿠키 Max-Age 도 이 값을 따른다)
 * @param issuer        토큰 iss 클레임 — 검증 시 일치해야 한다
 * @param adminUsername 초기 관리자 이름 (사용자가 0명일 때만 생성)
 * @param adminPassword 초기 관리자 비밀번호. 비면 임의 생성해 로그에 한 번 출력
 * @param cookieSecure  인증 쿠키의 Secure 속성. 브라우저는 http 에서 Secure 쿠키를 저장·전송하지 않으므로(localhost 예외)
 *                      TLS 없이 LAN IP 로 접속하는 개발 데모에서만 false. 운영(HTTPS)은 반드시 true
 */
@ConfigurationProperties("spatialcam.auth")
public record AuthProperties(
        String jwtSecret,
        @DefaultValue("8h") Duration tokenTtl,
        @DefaultValue("spatialcam-server") String issuer,
        @DefaultValue("admin") String adminUsername,
        String adminPassword,
        @DefaultValue("true") boolean cookieSecure) {
}
