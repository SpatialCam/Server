package com.spatialcam.server.stream;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * 실시간 스트림(SSE) 설정 ({@code spatialcam.stream.*}).
 *
 * @param maxPerUser  사용자당 동시 연결 상한 — 탭 여러 개·폰+노트북 정도. 대시보드는 앱 전체에 연결 1개를 쓴다
 * @param maxTotal    서버 전체 동시 연결 상한 — 연결당 소켓·버퍼를 쥐므로 무한히 받지 않는다
 * @param heartbeatMs 주석 줄(": ping") 주기 — 프록시·공유기의 유휴 연결 끊김 방지 + 죽은 연결 감지(전송 실패로 정리)
 * @param maxDuration 연결 최대 수명. 실제 수명은 min(이 값, 로그인 토큰 남은 수명) — 끝나면 브라우저가 자동 재연결
 * @param sendQueue   전송 대기열 상한 — 넘치면 신호를 버린다(클라이언트는 재연결·재조회로 수렴)
 */
@ConfigurationProperties("spatialcam.stream")
public record StreamProperties(
        @DefaultValue("5") int maxPerUser,
        @DefaultValue("50") int maxTotal,
        @DefaultValue("20000") long heartbeatMs,
        @DefaultValue("30m") Duration maxDuration,
        @DefaultValue("1000") int sendQueue) {
}
