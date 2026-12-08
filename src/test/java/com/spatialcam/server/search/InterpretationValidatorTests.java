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
                .withConditions(List.of("FALL", "fall", "SLEEPING"), List.of("dog", "DOG", "horse"),
                        List.of(new ParsedQuery.Place(57, "ON"), new ParsedQuery.Place(59, "UNDER"),
                                new ParsedQuery.Place(-1, null), new ParsedQuery.Place(0, "ON"),
                                new ParsedQuery.Place(62, "IN_FRONT")));
        InterpretationValidator.Result r = llm(p);
        assertThat(r.valid()).isTrue();
        assertThat(r.dropped()).isEqualTo(2 + 2 + 3);
        assertThat(r.normalized().types()).containsExactly("FALL");
        assertThat(r.normalized().subjects()).containsExactly("dog");
        assertThat(r.normalized().places()).containsExactly(new ParsedQuery.Place(57, "ON"),
                new ParsedQuery.Place(62, "IN_FRONT"));
        assertThat(r.normalized().people()).containsExactly("엄마");
        assertThat(r.normalized().text()).isEqualTo("거실");

        ParsedQuery good = p.withConditions(List.of("TRANSIT"), List.of("person", "cat"), List.of(new ParsedQuery.Place(13, null)));
        assertThat(llm(good).normalized()).isEqualTo(good);   // 이미 맞는 값은 그대로(규칙 해석의 계약 — normalized == parsed)
        assertThat(llm(good).dropped()).isZero();
    }

    /**
     * V8(검토 S2): 선택 표현이 없으면 종류는 우선순위의 하나(FALL &gt; LOITERING &gt; TRANSIT &gt; UNKNOWN_DETECTED) — LLM 이 여럿을 내도
     * match any 로 넓어지지 않는다. 선택 표현(-거나·또는·아니면)이 있으면 그대로. 버리는 것은 정규화라 dropped 에 세지 않는다.
     */
    @Test
    void v8SeveralKindsNarrowToOneUnlessTheQueryOffersAlternatives() {
        ParsedQuery several = new ParsedQuery(null, null, null, "", List.of())
                .withConditions(List.of("TRANSIT", "LOITERING", "FALL", "UNKNOWN_DETECTED"), List.of(), List.of());
        for (String q : List.of("들어와서 넘어진", "앉아 있다 넘어진 모르는 사람")) {
            InterpretationValidator.Result r = validator.validate(new QueryContext(q, REF, List.of()),
                    new Interpretation(several, Interpretation.Source.LLM, null));
            assertThat(r.valid()).as(q).isTrue();
            assertThat(r.normalized().types()).as(q).containsExactly("FALL");
            assertThat(r.dropped()).as(q).isZero();
        }
        ParsedQuery stayOrPass = several.withConditions(List.of("TRANSIT", "LOITERING"), List.of(), List.of());
        assertThat(validator.validate(new QueryContext("오래 머물다 나간", REF, List.of()),
                new Interpretation(stayOrPass, Interpretation.Source.LLM, null)).normalized().types())
                .containsExactly("LOITERING");
        for (String q : List.of("넘어지거나 나간", "넘어진 또는 나간 사람", "넘어졌든지 나갔든지", "머문 거 아니면 나간 거")) {
            assertThat(validator.validate(new QueryContext(q, REF, List.of()),
                    new Interpretation(stayOrPass, Interpretation.Source.LLM, null)).normalized().types())
                    .as(q).containsExactly("LOITERING", "TRANSIT");
        }
    }

    /** V8(검토 S3): 조건이 걸렸는데 남은 문장이 기능어뿐(의문사·전체 낱말·수 관형사·1음절)이면 빈 문장 — LLM 이 남겨도. */
    @Test
    void v8FunctionWordsLeftOverByTheModelBecomeAFilterOnlyQuery() {
        ParsedQuery fall = new ParsedQuery(null, null, null, "", List.of())
                .withConditions(List.of("FALL"), List.of(), List.of());
        for (String left : List.of("누가", "두", "누군가 혹시", "다", "모두", "전부", "어떤", "무슨", "스무", "몇 명이", "애")) {
            assertThat(llm(fall.withText(left)).normalized().text()).as(left).isEmpty();
        }
        for (String left : List.of("모르는 사람이", "빨간 옷", "현관으로", "들어와서")) {
            assertThat(llm(fall.withText(left)).normalized().text()).as(left).isEqualTo(left);
        }
        // 조건이 없으면 건드리지 않는다(이 기능 이전과 같다)
        assertThat(llm(new ParsedQuery(null, null, null, "누가", List.of("엄마"))).normalized().text()).isEqualTo("누가");
    }

    /**
     * V8(재검토 S1·N1): LLM 이 지침을 어겨 선택 표현 없이 종류를 여럿 내고 버린 종류의 낱말을 text 에서 지우거나 기능어를 남겨도, 결과는
     * 규칙 해석과 같다 — 규칙 결과에서 종류만 넓히고 text 를 바꾼 "지침 위반 답" 을 검증기에 넣어 규칙 결과와 통째로 비교한다(시간·사람·
     * 위치는 규칙 것 그대로). 시간·사람에 붙은 선택 표현(N1)도 두 경로가 같은 판정.
     */
    @org.junit.jupiter.params.ParameterizedTest(name = "{0} / {1} / \"{2}\"")
    @org.junit.jupiter.params.provider.CsvSource(delimiter = '|', textBlock = """
            누가 들어와서 넘어진 영상             | TRANSIT FALL           | ''
            누가 들어와서 넘어진 영상             | TRANSIT FALL           | 누가
            누가 들어와서 넘어진 영상             | FALL TRANSIT           | 누가 들어와서 영상
            현관으로 들어와서 넘어진 사람         | TRANSIT FALL           | 현관으로
            현관으로 들어와서 넘어진 사람         | TRANSIT FALL           | 현관으로 들어와서 사람
            오래 머물다 나간                      | LOITERING TRANSIT      | ''
            앉아 있다 넘어진                      | LOITERING FALL         | ''
            머물던 사람이 쓰러진 장면             | LOITERING FALL         | 사람이
            지나가다 소파에 앉아 있는             | TRANSIT LOITERING      | ''
            들어와서 오래 머물다 넘어진           | LOITERING FALL         | ''
            모르는 사람이 들어와서 넘어진         | UNKNOWN_DETECTED FALL  | ''
            어제 엄마가 들어와서 넘어진 영상      | TRANSIT FALL           | ''
            어제 또는 오늘 들어와서 넘어진        | TRANSIT FALL           | ''
            엄마 아니면 아빠가 들어와서 넘어진    | TRANSIT FALL           | ''
            넘어지거나 나간 사람                  | FALL TRANSIT           | 사람
            넘어진 거 아니면 나간 거              | FALL TRANSIT           | ''
            """)
    void v8GivesTheRuleInterpretationWhenTheModelIgnoresTheKindRule(String query, String types, String text) {
        QueryContext ctx = new QueryContext(query, REF, List.of("엄마", "아빠"));
        ParsedQuery byRule = new RuleBasedQueryInterpreter(new QueryParser()).interpret(ctx).parsed();
        ParsedQuery offRule = byRule.withConditions(List.of(types.split(" ")), byRule.subjects(), byRule.places())
                .withText(text);

        InterpretationValidator.Result r = validator.validate(ctx, new Interpretation(offRule, Interpretation.Source.LLM, null));

        assertThat(r.valid()).isTrue();
        assertThat(r.normalized()).isEqualTo(byRule);
        assertThat(r.dropped()).isZero();
    }

    /** V8 이 고친 것의 개수(재검토 N2 — 로그로 LLM 지침 위반을 센다). 지침대로인 답과 규칙 결과는 0. */
    @Test
    void v8CountsWhatItNormalized() {
        QueryContext ctx = new QueryContext("누가 들어와서 넘어진 영상", REF, List.of());
        ParsedQuery fall = new ParsedQuery(null, null, null, "", List.of()).withConditions(List.of("FALL"), List.of(), List.of());
        java.util.function.Function<ParsedQuery, InterpretationValidator.Normalization> v8 = p -> validator.validate(ctx,
                new Interpretation(p, Interpretation.Source.LLM, null)).normalization();

        assertThat(v8.apply(fall.withConditions(List.of("TRANSIT", "FALL"), List.of(), List.of()).withText("누가")))
                .isEqualTo(new InterpretationValidator.Normalization(1, 1, 1, 0));
        assertThat(v8.apply(fall.withText("누가 두"))).isEqualTo(new InterpretationValidator.Normalization(0, 0, 1, 1));
        assertThat(v8.apply(fall.withText("들어와서"))).isEqualTo(InterpretationValidator.Normalization.NONE);
        assertThat(v8.apply(new ParsedQuery(null, null, null, "누가 들어와서 넘어진 영상", List.of())).total()).isZero();   // 조건 없음
        Interpretation byRule = new RuleBasedQueryInterpreter(new QueryParser()).interpret(ctx);
        assertThat(validator.validate(ctx, byRule).normalization()).isEqualTo(InterpretationValidator.Normalization.NONE);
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
