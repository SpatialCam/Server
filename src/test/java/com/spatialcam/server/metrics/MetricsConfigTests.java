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
        registry.config().meterFilter(config.forbiddenTags()).meterFilter(config.serverUriLimit())
                .meterFilter(config.clientUriLimit());
    }

    @Test
    void forbiddenTagsAreStrippedButTheMeterStays() {
        for (String tag : MetricsConfig.FORBIDDEN_TAGS) {
            registry.counter("spatialcam.test." + tag, tag, "secret-value", "outcome", "ok").increment();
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

    @Test
    void otherMetersAreUntouched() {
        registry.counter("spatialcam.ingest", "kind", "clip", "result", "accepted").increment();
        assertThat(registry.get("spatialcam.ingest").counter().getId().getTags()).hasSize(2);
    }
}
