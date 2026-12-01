package com.spatialcam.server.device;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * 엣지 gRPC 기기 인증 설정 ({@code spatialcam.grpc.device-auth.*}, design/edge/grpc_security.md).
 *
 * @param enabled             기기 인증. 끄는 것은 개발 전용(사용자 결정 E) — 끄면 gRPC bind 주소가 loopback 이어야 기동한다
 *                            ({@code DeviceAuthConfig}). 기본 켜짐
 * @param cacheTtl            bcrypt 성공 결과 캐시 수명. 정확성과는 무관하다(호출마다 DB 의 현재 해시와 비교 — 비밀번호가
 *                            바뀌면 즉시 무효). 메모리·평문 수명 상한 용도
 * @param cacheMaxEntries     캐시 최대 항목 수(카메라 수보다 넉넉히)
 * @param maxConcurrentChecks 동시에 돌 수 있는 bcrypt 검사 수 — 실패 홍수가 CPU 를 다 쓰지 못하게(캐시 hit 는 상한과 무관)
 * @param checkWait           상한이 차 있을 때 자리를 기다리는 최대 시간. 넘으면 RESOURCE_EXHAUSTED(엣지: 일시 장애)
 * @param lastSeenInterval    cameras.last_seen_at 을 한 기기에 대해 이 간격에 한 번만 쓴다
 */
@ConfigurationProperties("spatialcam.grpc.device-auth")
public record DeviceAuthProperties(
        @DefaultValue("true") boolean enabled,
        @DefaultValue("10m") Duration cacheTtl,
        @DefaultValue("1024") int cacheMaxEntries,
        @DefaultValue("2") int maxConcurrentChecks,
        @DefaultValue("200ms") Duration checkWait,
        @DefaultValue("60s") Duration lastSeenInterval) {

    public DeviceAuthProperties {
        if (cacheTtl == null || cacheTtl.toMillis() < 1) {
            throw new IllegalArgumentException("spatialcam.grpc.device-auth.cache-ttl must be >= 1ms");
        }
        if (cacheMaxEntries < 1) {
            throw new IllegalArgumentException("spatialcam.grpc.device-auth.cache-max-entries must be >= 1");
        }
        if (maxConcurrentChecks < 1) {
            throw new IllegalArgumentException("spatialcam.grpc.device-auth.max-concurrent-checks must be >= 1");
        }
        if (checkWait == null || checkWait.isNegative()) {
            throw new IllegalArgumentException("spatialcam.grpc.device-auth.check-wait must be >= 0");
        }
        if (lastSeenInterval == null || lastSeenInterval.toMillis() < 1) {
            throw new IllegalArgumentException("spatialcam.grpc.device-auth.last-seen-interval must be >= 1ms");
        }
    }
}
