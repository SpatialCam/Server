package com.spatialcam.server.device;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

/** 실패 요약 줄에 peer 표본이 남는다 — 창의 첫 건이 정상 기기의 일시 실패여도 공격자 주소를 잃지 않게. */
class DeviceAuthLogTests {

    private final Logger logger = (Logger) LoggerFactory.getLogger(DeviceAuthInterceptor.class);
    private final ListAppender<ILoggingEvent> logs = new ListAppender<>();

    @BeforeEach
    void captureLogs() {
        logs.start();
        logger.addAppender(logs);
    }

    @AfterEach
    void releaseLogs() {
        logger.detachAppender(logs);
    }

    @Test
    void theSummaryNamesUpToFivePeers() {
        AtomicLong now = new AtomicLong(1_000_000_000L);
        DeviceAuthLog log = new DeviceAuthLog(Duration.ofSeconds(60), now::get);

        log.rejected("cam-home-01", "203.0.113.1");   // 정상 기기의 일시 실패가 창의 첫 건
        for (int i = 1; i <= 7; i++) {
            now.addAndGet(Duration.ofSeconds(5).toNanos());
            log.rejected("<guess>", "198.51.100." + i);
        }
        now.addAndGet(Duration.ofSeconds(30).toNanos());
        log.rejected("<guess>", "198.51.100.99");     // 창이 지남 → 요약

        List<String> lines = logs.list.stream().map(ILoggingEvent::getFormattedMessage).toList();
        assertThat(lines).hasSize(2);
        assertThat(lines.get(0)).contains("camera='cam-home-01'").contains("peer=203.0.113.1");
        assertThat(lines.get(1)).startsWith("8 more device authentication failures")
                .contains("cameras: <invalid>")
                .contains("peers: 198.51.100.1, 198.51.100.2, 198.51.100.3, 198.51.100.4, 198.51.100.5")
                .doesNotContain("198.51.100.6");
    }
}
