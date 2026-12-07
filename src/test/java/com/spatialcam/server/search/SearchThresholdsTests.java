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
        // 종류·주체·위치 조건(검색 조건 필터 12-08)도 시간·사람처럼 τ′
        ParsedQuery kind = plain.withConditions(List.of("FALL"), List.of(), List.of());
        ParsedQuery subject = plain.withConditions(List.of(), List.of("cat"), List.of());
        ParsedQuery place = plain.withConditions(List.of(), List.of(), List.of(new ParsedQuery.Place(57, "ON")));
        assertThat(T.forQuery(kind).text()).isEqualTo(0.7);
        assertThat(T.forQuery(subject).text()).isEqualTo(0.7);
        assertThat(T.forQuery(place).text()).isEqualTo(0.7);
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

    /** 검토 S1: 어색한 설정은 기동 WARN 대상(거부하지 않음). */
    @Test
    void oddConfigurationsAreReported() {
        assertThat(SearchThresholds.NONE.oddities()).isEmpty();
        assertThat(T.oddities()).isEmpty();
        assertThat(new SearchThresholds(0.8, -1, -1, null).oddities()).singleElement()
                .satisfies(w -> assertThat(w).startsWith("threshold mixes"));
        assertThat(new SearchThresholds(0.5, 0.3, 0.3, new SearchThresholds.Signals(0.6, 0.2, 0.2)).oddities())
                .anySatisfy(w -> assertThat(w).contains("stricter"));
        assertThat(new SearchThresholds(0.5, 0.3, 0.3, new SearchThresholds.Signals(0.4, -1, 0.2)).oddities())
                .anySatisfy(w -> assertThat(w).startsWith("threshold.relaxed mixes"));
    }

    /** 검토 S4: 프로퍼티 바인딩(기본 −1, 부분 설정)과 범위 밖 값의 기동 실패. */
    @Test
    void propertiesBindAndOutOfRangeValuesFailStartup() {
        org.springframework.boot.test.context.runner.ApplicationContextRunner runner =
                new org.springframework.boot.test.context.runner.ApplicationContextRunner()
                        .withUserConfiguration(Props.class);
        runner.run(ctx -> assertThat(ctx.getBean(SearchThresholds.class)).isEqualTo(SearchThresholds.NONE));
        runner.withPropertyValues("spatialcam.rag.threshold.text=0.8", "spatialcam.rag.threshold.relaxed.frame=0.2")
                .run(ctx -> {
                    SearchThresholds t = ctx.getBean(SearchThresholds.class);
                    assertThat(t.text()).isEqualTo(0.8);
                    assertThat(t.frame()).isEqualTo(-1);
                    assertThat(t.relaxed().frame()).isEqualTo(0.2);
                    assertThat(t.relaxed().text()).isEqualTo(-1);
                });
        runner.withPropertyValues("spatialcam.rag.threshold.person=1.5").run(ctx -> assertThat(ctx).hasFailed());
        runner.withPropertyValues("spatialcam.rag.threshold.relaxed.text=-2").run(ctx -> assertThat(ctx).hasFailed());
    }

    /**
     * 6-4 S6: .env.example 의 환경 변수(relaxed binding)가 실제로 τ 에 닿는지, 주석만 풀고 값을 비운 줄은 어떻게 되는지.
     * (compose 는 빈 값을 빈 문자열 환경 변수로 넘긴다 — 같은 모양의 property source 로 확인)
     */
    @Test
    void environmentVariablesReachTheThresholdsAndEmptyOnesFailStartup() {
        org.springframework.boot.test.context.runner.ApplicationContextRunner runner =
                new org.springframework.boot.test.context.runner.ApplicationContextRunner()
                        .withUserConfiguration(Props.class);
        runner.withInitializer(env(Map.of("SPATIALCAM_RAG_THRESHOLD_TEXT", "0.42",
                        "SPATIALCAM_RAG_THRESHOLD_RELAXED_PERSON", "0.3")))
                .run(ctx -> {
                    SearchThresholds t = ctx.getBean(SearchThresholds.class);
                    assertThat(t.text()).isEqualTo(0.42);
                    assertThat(t.relaxed().person()).isEqualTo(0.3);
                });
        // 빈 문자열은 null 로 변환되고 primitive double 에 넣을 수 없어 기동 실패 — 기본 −1 로 조용히 넘어가지 않는다(실측).
        // 운영자가 "값을 넣었다고 생각했는데 꺼져 있음" 보다 낫다. 오류에 프로퍼티 이름이 나온다.
        runner.withInitializer(env(Map.of("SPATIALCAM_RAG_THRESHOLD_TEXT", "")))
                .run(ctx -> assertThat(ctx).hasFailed().getFailure()
                        .hasStackTraceContaining("spatialcam.rag.threshold.text"));
    }

    /** 이름이 "-systemEnvironment" 로 끝나면 Boot 가 OS 환경 변수와 같은 규칙(대문자·_)으로 읽는다. */
    private static org.springframework.context.ApplicationContextInitializer<org.springframework.context.ConfigurableApplicationContext>
            env(Map<String, Object> vars) {
        return ctx -> ctx.getEnvironment().getPropertySources().addFirst(
                new org.springframework.core.env.SystemEnvironmentPropertySource("test-systemEnvironment", vars));
    }

    @org.springframework.context.annotation.Configuration(proxyBeanMethods = false)
    @org.springframework.boot.context.properties.EnableConfigurationProperties(SearchThresholds.class)
    static class Props {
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
