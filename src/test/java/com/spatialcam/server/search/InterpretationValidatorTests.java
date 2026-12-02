package com.spatialcam.server.search;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.TreeSet;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Test;

import com.spatialcam.server.search.InterpretationValidator.Rule;

/** 불변식 V1–V6 하나씩 — 거부는 규칙 id 만, 정규화(V3 24시간 → null, V5 공백)는 고쳐 쓴다. */
class InterpretationValidatorTests {

    private static final Instant REF = Instant.parse("2026-11-25T12:00:00Z");
    private static final QueryContext CTX = new QueryContext("어제 엄마가 넘어진 영상", REF, List.of("엄마", "Jisu"));
    private final InterpretationValidator validator = new InterpretationValidator();

    private InterpretationValidator.Result llm(ParsedQuery p) {
        return validator.validate(CTX, new Interpretation(p, Interpretation.Source.LLM, null));
    }

    private static ParsedQuery range(Instant from, Instant to) {
        return new ParsedQuery(from, to, null, "넘어진 영상", List.of());
    }

    @Test
    void aWellFormedInterpretationPassesUnchanged() {
        ParsedQuery p = new ParsedQuery(REF.minus(Duration.ofDays(1)), REF, new TreeSet<>(List.of(18, 19)), "넘어진 영상",
                List.of("엄마"));
        InterpretationValidator.Result r = llm(p);
        assertThat(r.valid()).isTrue();
        assertThat(r.normalized()).isEqualTo(p);
    }

    @Test
    void v1RangeMustRunForward() {
        assertThat(llm(range(REF, REF)).violations()).containsExactly(Rule.V1_RANGE_ORDER);
        assertThat(llm(range(REF, REF.minusSeconds(1))).violations()).contains(Rule.V1_RANGE_ORDER);
    }

    @Test
    void v2RangeStaysWithinTenYearsBackAndAMonthAhead() {
        Instant oldest = REF.minus(Duration.ofDays(InterpretationValidator.MAX_SPAN_DAYS));
        Instant latest = REF.plus(Duration.ofDays(InterpretationValidator.MAX_FUTURE_DAYS));
        assertThat(llm(range(oldest, REF)).valid()).isTrue();                                   // 경계 포함
        assertThat(llm(range(REF, latest)).valid()).isTrue();
        assertThat(llm(range(oldest.minusSeconds(1), REF)).violations()).containsExactly(Rule.V2_RANGE_BOUNDS);
        assertThat(llm(range(REF, latest.plusSeconds(1))).violations()).containsExactly(Rule.V2_RANGE_BOUNDS);
        assertThat(llm(range(Instant.parse("2099-01-01T00:00:00Z"), Instant.parse("2099-01-02T00:00:00Z"))).violations())
                .containsExactly(Rule.V2_RANGE_BOUNDS);                                          // 지어낸 먼 미래
    }

    @Test
    void v3AllDayHoursAreNormalizedAndOutOfRangeHoursRejected() {
        TreeSet<Integer> allDay = IntStream.range(0, 24).boxed().collect(Collectors.toCollection(TreeSet::new));
        InterpretationValidator.Result r = llm(new ParsedQuery(null, null, allDay, "넘어진 영상", List.of()));
        assertThat(r.valid()).isTrue();
        assertThat(r.normalized().hoursKst()).isNull();
        assertThat(llm(new ParsedQuery(null, null, new TreeSet<>(List.of(24)), "넘어진", List.of())).violations())
                .containsExactly(Rule.V3_HOURS);
        assertThat(llm(new ParsedQuery(null, null, new TreeSet<>(List.of(-1, 3)), "넘어진", List.of())).violations())
                .containsExactly(Rule.V3_HOURS);
        assertThat(llm(new ParsedQuery(null, null, new TreeSet<>(), "넘어진", List.of())).violations())
                .containsExactly(Rule.V3_HOURS);
    }

    @Test
    void v4PeopleMustBeRegisteredNamesWithoutDuplicates() {
        assertThat(llm(new ParsedQuery(null, null, null, "넘어진", List.of("jisu"))).valid()).isTrue();   // nameKey 비교
        assertThat(llm(new ParsedQuery(null, null, null, "넘어진", List.of("할머니"))).violations())
                .containsExactly(Rule.V4_PEOPLE);                                                // 지어낸 이름
        assertThat(llm(new ParsedQuery(null, null, null, "넘어진", List.of("Jisu", "jisu"))).violations())
                .containsExactly(Rule.V4_PEOPLE);                                                // 같은 사람 두 번
        assertThat(llm(new ParsedQuery(null, null, null, "넘어진", List.of(" "))).violations())
                .containsExactly(Rule.V4_PEOPLE);
    }

    @Test
    void v5TextIsNormalizedAndBounded() {
        InterpretationValidator.Result r = llm(new ParsedQuery(null, null, null, " 넘어진 영상​ ", List.of()));
        assertThat(r.valid()).isTrue();
        assertThat(r.normalized().text()).isEqualTo("넘어진 영상");
        assertThat(llm(new ParsedQuery(null, null, null, "가".repeat(200), List.of())).valid()).isTrue();
        assertThat(llm(new ParsedQuery(null, null, null, "가".repeat(201), List.of())).violations())
                .containsExactly(Rule.V5_TEXT);
    }

    @Test
    void v6AnEmptiedQueryIsRejectedForModelsButNotForTheRuleParser() {
        ParsedQuery empty = new ParsedQuery(null, null, null, "", List.of());
        assertThat(llm(empty).violations()).containsExactly(Rule.V6_EMPTY);
        assertThat(validator.validate(CTX, Interpretation.rule(empty)).valid()).isTrue();
        QueryContext punctuation = new QueryContext("?!", REF, List.of());
        assertThat(validator.validate(punctuation, new Interpretation(empty, Interpretation.Source.LLM, null)).valid())
                .isTrue();                                                                       // 원 질의에도 글자가 없음
        assertThat(llm(new ParsedQuery(null, null, null, "", List.of("엄마"))).valid()).isTrue();   // 사람 조건은 남음
    }

    @Test
    void contextAndResultsDoNotPrintPrivateText() {
        assertThat(CTX.toString()).doesNotContain("엄마").doesNotContain("넘어진").contains("length=13").contains("names=2");
        assertThat(llm(range(REF, REF)).violations().toString()).doesNotContain("넘어진");
    }
}
