package com.spatialcam.server.metrics;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

/** MetricsConfig 의 필터 자체: 금지 태그는 떨어지고, uri 고유값은 상한 뒤로 버려진다. */
class MetricsConfigTests {

    SimpleMeterRegistry registry;

    @BeforeEach
    void setUp() {
        MetricsConfig config = new MetricsConfig();
        registry = new SimpleMeterRegistry();
        registry.config().meterFilter(config.appTagAllowlist()).meterFilter(config.forbiddenTags()).meterFilter(config.serverUriLimit())
                .meterFilter(config.clientUriLimit());
    }

    @Test
    void forbiddenTagsAreStrippedButTheMeterStays() {
        for (String tag : MetricsConfig.FORBIDDEN_TAGS) {
            registry.counter("other.test." + tag, tag, "secret-value", "outcome", "ok").increment();
        }
        assertThat(registry.getMeters()).hasSize(MetricsConfig.FORBIDDEN_TAGS.length);
        for (Meter m : registry.getMeters()) {
            assertThat(m.getId().getTags()).extracting(t -> t.getKey()).containsExactly("outcome");
        }
    }

    @Test
    void uriTagsBeyondTheCapAreDropped() {
        for (String name : new String[] {"http.server.requests", "http.client.requests"}) {
            for (int i = 0; i < MetricsConfig.MAX_URI_TAGS + 20; i++) {
                registry.timer(name, "uri", "/p/" + i, "method", "GET").record(java.time.Duration.ofMillis(1));
            }
            assertThat(registry.find(name).timers()).as(name).hasSize(MetricsConfig.MAX_URI_TAGS);
        }
    }

    /** spatialcam.* 는 허용 목록: 목록 밖 태그 키가 하나라도 있으면 지표째 버린다(금지 목록에 없는 이름이어도). */
    @Test
    void appMetersWithTagsOutsideTheAllowlistAreDropped() {
        registry.counter("spatialcam.x", "kind", "clip", "result", "stored").increment();
        registry.counter("spatialcam.y", "kind", "clip", "nickname", "jisu").increment();
        registry.counter("spatialcam.z", "kind", "clip", "camera", "cam-1").increment();
        assertThat(registry.find("spatialcam.x").counter()).isNotNull();
        assertThat(registry.find("spatialcam.y").counter()).isNull();
        // 금지 이름은 (map 단계에서) 먼저 떼어지고 남은 태그로 허용 목록을 본다 — 어느 쪽이든 값은 나가지 않는다
        assertThat(registry.get("spatialcam.z").counter().getId().getTags()).extracting(t -> t.getKey()).containsExactly("kind");
        // 내장 지표는 허용 목록 대상이 아니다
        registry.counter("jvm.custom", "area", "heap", "id", "G1 Eden").increment();
        assertThat(registry.get("jvm.custom").counter().getId().getTags()).hasSize(2);
    }

    @Test
    void otherMetersAreUntouched() {
        registry.counter("spatialcam.ingest", "kind", "clip", "result", "accepted").increment();
        assertThat(registry.get("spatialcam.ingest").counter().getId().getTags()).hasSize(2);
    }
}
