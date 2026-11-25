package com.spatialcam.server.stream;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;

import org.junit.jupiter.api.Test;

/** 스트림 수명 = min(최대 수명, 토큰 남은 수명), 최소 1초. */
class StreamLifetimeTests {

    private static final Instant NOW = Instant.parse("2026-11-25T09:00:00Z");
    private static final Duration MAX = Duration.ofMinutes(30);

    @Test
    void longLivedTokenIsCappedAtMaxDuration() {
        assertThat(StreamController.lifetime(NOW.plus(Duration.ofHours(8)), NOW, MAX)).isEqualTo(MAX);
    }

    @Test
    void streamDoesNotOutliveTheToken() {
        assertThat(StreamController.lifetime(NOW.plus(Duration.ofMinutes(7)), NOW, MAX))
                .isEqualTo(Duration.ofMinutes(7));
    }

    @Test
    void expiringTokenGetsTheOneSecondFloor() {
        // 0 이하를 넘기면 SseEmitter 가 "시간 제한 없음" 으로 해석한다 — 오히려 무한히 열려 버린다
        assertThat(StreamController.lifetime(NOW, NOW, MAX)).isEqualTo(Duration.ofSeconds(1));
        assertThat(StreamController.lifetime(NOW.minusSeconds(30), NOW, MAX)).isEqualTo(Duration.ofSeconds(1));
    }
}
