package com.spatialcam.server.search;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

/** 임계 장치(6-3 B) — 판정·τ/τ′ 선택·검증. */
class SearchThresholdsTests {

    static final SearchThresholds T = new SearchThresholds(0.8, 0.3, 0.25, new SearchThresholds.Signals(0.7, 0.2, 0.2));

    @Test
    void anySignalAtOrAboveItsThresholdPasses() {
        SearchThresholds.Signals s = T.strict();
        assertThat(s.passes(Map.of("text", 0.8))).isTrue();                      // 같음 = 통과
        assertThat(s.passes(Map.of("text", 0.79))).isFalse();
        assertThat(s.passes(Map.of("text", 0.5, "frame", 0.31))).isTrue();      // 하나라도
        assertThat(s.passes(Map.of("text", 0.5, "frame", 0.29, "person", 0.24))).isFalse();
        assertThat(s.passes(Map.of())).isFalse();
        assertThat(s.passes(Map.of("unknown-signal", 1.0))).isFalse();
    }

    @Test
    void relaxedThresholdsApplyToTimeOrPeopleConditions() {
        Instant from = Instant.parse("2026-11-24T00:00:00Z");
        ParsedQuery plain = new ParsedQuery(null, null, null, "강아지");
        ParsedQuery timed = new ParsedQuery(from, from.plusSeconds(86_400), null, "강아지");
        ParsedQuery hours = new ParsedQuery(null, null, new java.util.TreeSet<>(List.of(18, 19)), "강아지");
        ParsedQuery person = new ParsedQuery(null, null, null, "넘어짐", List.of("엄마"));

        assertThat(T.forQuery(plain).text()).isEqualTo(0.8);
        assertThat(T.forQuery(timed).text()).isEqualTo(0.7);
        assertThat(T.forQuery(hours).text()).isEqualTo(0.7);
        assertThat(T.forQuery(person).text()).isEqualTo(0.7);
    }

    @Test
    void theDefaultLetsEverythingThrough() {
        assertThat(SearchThresholds.NONE.strict().passes(Map.of("text", -1.0))).isTrue();
        assertThat(SearchThresholds.NONE.relaxed().passes(Map.of("person", -0.3))).isTrue();
    }

    @Test
    void valuesOutsideTheCosineRangeAreRejected() {
        assertThatThrownBy(() -> new SearchThresholds(1.01, 0, 0, null)).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("threshold.text");
        assertThatThrownBy(() -> new SearchThresholds(0, Double.NaN, 0, null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new SearchThresholds.Signals(0, 0, -1.5)).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("relaxed.person");
        assertThat(new SearchThresholds(0, 0, 0, null).relaxed().text()).isEqualTo(-1);
    }

    @Test
    void cosinesAreTakenPerSignalForOneEvent() {
        List<List<QdrantClient.ScoredPoint>> signals = List.of(
                List.of(new QdrantClient.ScoredPoint("a", 0.9, "a"), new QdrantClient.ScoredPoint("b", 0.8, "b")),
                List.of(new QdrantClient.ScoredPoint("b", 0.4, "b")),
                List.of());
        assertThat(SearchService.cosines(List.of("text", "frame", "person"), signals, "b"))
                .containsExactly(Map.entry("text", 0.8), Map.entry("frame", 0.4));
    }
}
