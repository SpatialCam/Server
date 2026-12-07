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
        assertThat(llm(empty.withConditions(List.of("LOITERING"), List.of(), List.of())).valid()).isTrue();   // 종류 조건도
        assertThat(llm(empty.withConditions(List.of(), List.of(), List.of(new ParsedQuery.Place(57, null)))).valid())
                .isTrue();
        // 버려지고 나면 아무 조건도 없는 해석 — 다시 빈 해석(V6)
        assertThat(llm(empty.withConditions(List.of("SLEEPING"), List.of(), List.of())).violations())
                .containsExactly(Rule.V6_EMPTY);
    }

    /** V7: 닫힌 어휘 밖의 종류·주체·위치 값은 버린다(거부 아님) — 개수만 알린다, 나머지 해석은 그대로. */
    @Test
    void v7ConditionValuesOutsideTheVocabularyAreDropped() {
        ParsedQuery p = new ParsedQuery(null, null, null, "거실", List.of("엄마"))
                .withConditions(List.of("FALL", "fall", "SLEEPING", "UNKNOWN_DETECTED"), List.of("dog", "DOG", "horse"),
                        List.of(new ParsedQuery.Place(57, "ON"), new ParsedQuery.Place(59, "UNDER"),
                                new ParsedQuery.Place(-1, null), new ParsedQuery.Place(0, "ON"),
                                new ParsedQuery.Place(62, "IN_FRONT")));
        InterpretationValidator.Result r = llm(p);
        assertThat(r.valid()).isTrue();
        assertThat(r.dropped()).isEqualTo(2 + 2 + 3);
        assertThat(r.normalized().types()).containsExactly("FALL", "UNKNOWN_DETECTED");
        assertThat(r.normalized().subjects()).containsExactly("dog");
        assertThat(r.normalized().places()).containsExactly(new ParsedQuery.Place(57, "ON"),
                new ParsedQuery.Place(62, "IN_FRONT"));
        assertThat(r.normalized().people()).containsExactly("엄마");
        assertThat(r.normalized().text()).isEqualTo("거실");

        ParsedQuery good = p.withConditions(List.of("TRANSIT"), List.of("person", "cat"), List.of(new ParsedQuery.Place(13, null)));
        assertThat(llm(good).normalized()).isEqualTo(good);   // 이미 맞는 값은 그대로(규칙 해석의 계약 — normalized == parsed)
        assertThat(llm(good).dropped()).isZero();
    }

    /** ParsedQuery 의 조건 정규화 — 정렬·중복 제거, 같은 가구의 관계 무관은 ON·IN_FRONT 를 덮는다. */
    @Test
    void conditionsAreCanonical() {
        ParsedQuery p = new ParsedQuery(null, null, null, "", List.of()).withConditions(
                List.of("TRANSIT", "FALL", "FALL"), List.of("dog", "cat", "dog"),
                List.of(new ParsedQuery.Place(62, "IN_FRONT"), new ParsedQuery.Place(57, "ON"),
                        new ParsedQuery.Place(62, null), new ParsedQuery.Place(57, "ON")));
        assertThat(p.types()).containsExactly("FALL", "TRANSIT");
        assertThat(p.subjects()).containsExactly("cat", "dog");
        assertThat(p.places()).containsExactly(new ParsedQuery.Place(57, "ON"), new ParsedQuery.Place(62, null));
        assertThat(p.hasEventConditions()).isTrue();
        assertThat(new ParsedQuery(null, null, null, "x", List.of()).hasEventConditions()).isFalse();
    }

    @Test
    void contextAndResultsDoNotPrintPrivateText() {
        assertThat(CTX.toString()).doesNotContain("엄마").doesNotContain("넘어진").contains("length=13").contains("names=2");
        assertThat(llm(range(REF, REF)).violations().toString()).doesNotContain("넘어진");
        // 검증 전 해석기 출력의 어휘 밖 값(무엇이 들었을지 모른다)은 toString 에 원문으로 나가지 않는다
        ParsedQuery raw = new ParsedQuery(null, null, null, "넘어진 영상", List.of("엄마"))
                .withConditions(List.of("FALL", "엄마가 넘어짐"), List.of("엄마"), List.of(new ParsedQuery.Place(57, "엄마")));
        assertThat(raw.toString()).doesNotContain("엄마").doesNotContain("넘어진").contains("FALL").contains("57/?");
    }
}
