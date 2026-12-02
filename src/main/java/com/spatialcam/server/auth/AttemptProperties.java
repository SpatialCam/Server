package com.spatialcam.server.auth;

import java.time.Duration;
import java.util.Objects;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * 실패 시도 제한 설정({@code spatialcam.auth.attempts.*}) — 값은 application.properties 에 모두 적는다(경로마다 기본이 달라서). 빠지거나
 * 1 미만·0 이하 시간이면 기동이 실패한다.
 *
 * @param login      로그인 — 쌍 (username, IP), 대상 username, IP
 * @param recovery   비밀번호 찾기 — 쌍 (cameraId, IP), 대상 cameraId, IP
 * @param claim      카메라 등록(인증 필요) — 쌍 (userId, cameraId), 대상 userId, IP
 * @param maxEntries 카운터 수 상한(메모리) — 넘으면 끝난 것부터, 그래도 넘으면 잠기지 않은 오래된 것부터 버린다
 */
@ConfigurationProperties("spatialcam.auth.attempts")
public record AttemptProperties(Scope login, Scope recovery, Scope claim, @DefaultValue("100000") int maxEntries) {

    public AttemptProperties {
        Objects.requireNonNull(login, "spatialcam.auth.attempts.login is required");
        Objects.requireNonNull(recovery, "spatialcam.auth.attempts.recovery is required");
        Objects.requireNonNull(claim, "spatialcam.auth.attempts.claim is required");
        if (maxEntries < 1000) {
            throw new IllegalArgumentException("spatialcam.auth.attempts.max-entries must be at least 1000");
        }
    }

    /**
     * 한 경로의 세 카운터와 잠금 시간. 한 카운터가 창 안에서 max 번 실패하면 그 카운터가 lockout 동안 잠긴다(고정 창 — 첫 실패부터).
     */
    public record Scope(Limit pair, Limit subject, Limit ip, Duration lockout) {

        public Scope {
            Objects.requireNonNull(pair, "pair limit is required");
            Objects.requireNonNull(subject, "subject limit is required");
            Objects.requireNonNull(ip, "ip limit is required");
            if (lockout == null || lockout.isNegative() || lockout.isZero()) {
                throw new IllegalArgumentException("lockout must be positive");
            }
        }
    }

    public record Limit(int max, Duration window) {

        public Limit {
            if (max < 1) {
                throw new IllegalArgumentException("attempt limit max must be at least 1");
            }
            if (window == null || window.isNegative() || window.isZero()) {
                throw new IllegalArgumentException("attempt limit window must be positive");
            }
        }
    }
}
