package com.spatialcam.server.search;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** 규칙 해석의 종류·주체·위치 낱말 사전(검색 조건 필터 12-08) — LLM 이 실패하거나 꺼져도 같은 조건이 걸린다. */
class ConditionWordsTests {

    private static final Instant REF = Instant.parse("2026-11-25T12:00:00Z");   // 수요일 21:00 KST
    private final RuleBasedQueryInterpreter rule = new RuleBasedQueryInterpreter(new QueryParser());

    private ParsedQuery parse(String query, String... names) {
        return rule.interpret(new QueryContext(query, REF, List.of(names))).parsed();
    }

    private static ParsedQuery.Place place(int classId, String relation) {
        return new ParsedQuery.Place(classId, relation);
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = '|', nullValues = "-", textBlock = """
            머무는 영상                 | LOITERING        | ''
            머물던 장면 찾아줘          | LOITERING        | ''
            오래 머문 장면              | LOITERING        | ''
            앉아 있는 사람              | LOITERING        | ''
            체류                        | LOITERING        | ''
            넘어진 사람                 | FALL             | ''
            쓰러진 할머니               | FALL             | 할머니
            넘어져 있던 사람            | FALL             | ''
            현관으로 나간 사람          | TRANSIT          | 현관으로
            지나간 사람                 | TRANSIT          | ''
            들어온 사람                 | TRANSIT          | ''
            이동                        | TRANSIT          | ''
            낯선 사람                   | UNKNOWN_DETECTED | ''
            모르는 사람 영상            | UNKNOWN_DETECTED | ''
            처음 보는 사람              | UNKNOWN_DETECTED | ''
            모르는 사람이 넘어진        | FALL             | 모르는 사람이
            넘어지는 사람               | FALL             | ''
            넘어짐                      | FALL             | ''
            넘어졌던 아이               | FALL             | 아이
            쓰러져 있던 사람            | FALL             | ''
            자빠진 사람                 | FALL             | ''
            넘어질 뻔한                 | FALL             | 뻔한
            낙상                        | FALL             | ''
            들어와서 앉은 사람          | TRANSIT          | 앉은
            """)
    void eventKindWordsBecomeTypesAndLeaveTheText(String query, String type, String text) {
        ParsedQuery p = parse(query);
        assertThat(p.types()).as(query).containsExactly(type);
        assertThat(p.text()).as(query).isEqualTo(text);
    }

    @Test
    void animalsBecomeSubjectsButAPlainPersonDoesNot() {
        assertThat(parse("강아지")).satisfies(p -> {
            assertThat(p.subjects()).containsExactly("dog");
            assertThat(p.text()).isEmpty();
        });
        assertThat(parse("고양이가 들어온")).satisfies(p -> {
            assertThat(p.subjects()).containsExactly("cat");
            assertThat(p.types()).containsExactly("TRANSIT");
            assertThat(p.text()).isEmpty();
        });
        assertThat(parse("개랑 고양이").subjects()).containsExactly("cat", "dog");
        assertThat(parse("가방 두 개")).satisfies(p -> {                 // 숫자 뒤 "개" 는 단위
            assertThat(p.subjects()).isEmpty();
            assertThat(p.text()).isEqualTo("가방 두 개");
        });
        assertThat(parse("넘어진 사람").subjects()).isEmpty();          // 사람은 규칙 조건이 아니다
        assertThat(parse("이 개가 넘어진")).satisfies(p -> {             // 지시어 "이" 는 수 표현이 아니다
            assertThat(p.subjects()).containsExactly("dog");
            assertThat(p.types()).containsExactly("FALL");
            assertThat(p.text()).isEmpty();                              // 혼자 남은 1음절은 기능어(검토 S3)
        });
    }

    /** 수 표현 + 개 는 단위(검토 N6) — 고유어·합성·큰 수·숫자 범위. 조건이 없으니 질의도 그대로. */
    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = '|', textBlock = """
            가방 스무 개
            사과 백 개
            공 2~3 개
            공 2 ~ 3 개
            컵 두세 개
            상자 열두 개
            의자 서너 개를 옮긴
            """)
    void aCountBeforeGaeIsAUnitNotADog(String query) {
        // 시간 파서를 거치지 않고 남은 문장에 바로(숫자 범위가 시간으로 읽히는지와 무관하게 사전만 본다)
        ParsedQuery p = ConditionWords.apply(new ParsedQuery(null, null, null, query, List.of()));
        assertThat(p.subjects()).as(query).isEmpty();
    }

    /** FALL 은 넘어지다·쓰러지다의 활용만(검토 S1) — "넘어서"(시간·경계를 넘다), "넘어간", "쓰러뜨린" 은 넘어짐이 아니다. */
    @Test
    void crossingOverIsNotAFall() {
        assertThat(parse("12시 넘어서 들어온 사람")).satisfies(p -> {
            assertThat(p.types()).containsExactly("TRANSIT");
            assertThat(p.text()).doesNotContain("들어온");
        });
        assertThat(parse("문턱 넘어간 사람").hasEventConditions()).isFalse();
        assertThat(parse("선을 넘어서 온 고양이")).satisfies(p -> {
            assertThat(p.types()).isEmpty();
            assertThat(p.subjects()).containsExactly("cat");
        });
        assertThat(parse("의자를 쓰러뜨린 아이").hasEventConditions()).isFalse();
    }

    /**
     * 종류가 여럿이면(검토 S2, 사용자 결정 a′): 선택 표현이 없으면 FALL &gt; LOITERING &gt; TRANSIT 하나만, 버린 종류의 낱말은 의미 문장에
     * 남는다. -거나·또는·아니면 이 있으면 모두(match any).
     */
    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = '|', textBlock = """
            들어와서 넘어진                 | FALL                 | 들어와서
            현관으로 들어와서 넘어진 사람   | FALL                 | 현관으로 들어와서
            오래 머물다 나간                | LOITERING            | 나간
            앉아 있다 넘어진                | FALL                 | 앉아 있다
            머물던 사람이 쓰러진 장면       | FALL                 | 머물던
            지나가다 소파에 앉아 있는       | LOITERING            | 지나가다
            넘어지거나 나간                 | FALL TRANSIT         | ''
            머물거나 지나간 사람            | LOITERING TRANSIT    | ''
            넘어진 또는 나간 사람           | FALL TRANSIT         | ''
            쓰러졌든지 오래 머물렀든지      | FALL LOITERING       | ''
            넘어진 거 아니면 나간 거        | FALL TRANSIT         | ''
            """)
    void severalKindsNarrowToOneUnlessOfferedAsAlternatives(String query, String types, String text) {
        ParsedQuery p = parse(query);
        assertThat(p.types()).as(query).containsExactlyInAnyOrder(types.split(" "));
        assertThat(p.text()).as(query).isEqualTo(text);
    }

    /**
     * 재검토 N1: 선택 표현은 종류 낱말에 붙거나(-거나·-든지) 서로 다른 두 종류 낱말 사이에 있을 때만 종류의 선택지다. 시간·사람에 붙은
     * "또는"·"아니면" 은 종류를 넓히지 않는다 — 원 질의의 낱말 위치로 본다(시간 파서가 지운 "또는" 도).
     */
    @Test
    void anAlternativeCountsOnlyBetweenKindWords() {
        assertThat(parse("어제 또는 오늘 들어와서 넘어진")).satisfies(p -> {
            assertThat(p.types()).containsExactly("FALL");
            assertThat(p.text()).isEqualTo("들어와서");
            assertThat(p.hasDateRange()).isTrue();
        });
        assertThat(parse("엄마 아니면 아빠가 들어와서 넘어진", "엄마", "아빠")).satisfies(p -> {
            assertThat(p.types()).containsExactly("FALL");
            assertThat(p.text()).isEqualTo("들어와서");
            assertThat(p.people()).containsExactly("엄마", "아빠");
        });
        assertThat(parse("어제 또는 오늘 넘어진")).satisfies(p -> {
            assertThat(p.types()).containsExactly("FALL");
            assertThat(p.text()).isEmpty();
        });
        assertThat(parse("넘어진 또는 나간 사람").types()).containsExactly("FALL", "TRANSIT");
        assertThat(parse("넘어지거나 나간").types()).containsExactly("FALL", "TRANSIT");
        assertThat(parse("머문 아니면 지나간").types()).containsExactly("LOITERING", "TRANSIT");
        assertThat(parse("넘어지거나, 나간 사람").types()).containsExactly("FALL", "TRANSIT");   // 뒤 기호
        // 같은 종류 둘 사이의 "또는" 은 종류의 선택지가 아니다 — 나간 은 의미 문장으로
        assertThat(parse("넘어진 또는 쓰러진 사람이 나간")).satisfies(p -> {
            assertThat(p.types()).containsExactly("FALL");
            assertThat(p.text()).isEqualTo("나간");
        });

        assertThat(ConditionWords.offersAlternatives("어제 또는 오늘 들어와서 넘어진")).isFalse();
        assertThat(ConditionWords.offersAlternatives("엄마 아니면 아빠가 들어와서 넘어진")).isFalse();
        assertThat(ConditionWords.offersAlternatives("넘어진 거 아니면 나간 거")).isTrue();   // 사이의 잡음 낱말은 건너뛴다
        assertThat(ConditionWords.offersAlternatives("빨간 옷 또는 파란 옷")).isFalse();
        assertThat(ConditionWords.offersAlternatives("")).isFalse();
    }

    /** 재검토 S1: 원 질의에서 남길 종류가 아닌 종류로 읽힌 낱말(붙은 오래·있는, 다른 종류가 있을 때의 낯선 사람 표현 포함). */
    @Test
    void kindWordsBesidesTheKeptKindComeInQueryOrder() {
        assertThat(ConditionWords.kindWordsBesides("어제 엄마가 들어와서 오래 머물다 넘어진 영상", SearchVocabulary.EventKind.FALL))
                .containsExactly("들어와서", "오래", "머물다");
        assertThat(ConditionWords.kindWordsBesides("앉아 있다 넘어진", SearchVocabulary.EventKind.FALL))
                .containsExactly("앉아", "있다");
        assertThat(ConditionWords.kindWordsBesides("모르는 사람이 넘어진", SearchVocabulary.EventKind.FALL))
                .containsExactly("모르는", "사람이");
        assertThat(ConditionWords.kindWordsBesides("모르는 사람이 넘어진", SearchVocabulary.EventKind.UNKNOWN_DETECTED))
                .containsExactly("넘어진");
        assertThat(ConditionWords.kindWordsBesides("12시 넘어서 들어온 사람", SearchVocabulary.EventKind.TRANSIT)).isEmpty();
        assertThat(ConditionWords.withoutFiller("누가 현관으로 들어온 사람 영상")).isEqualTo("현관으로 들어온");
        assertThat(ConditionWords.withoutFiller("모르는 사람이")).isEqualTo("모르는 사람이");
    }

    /** 조건을 뺀 뒤 남은 것이 기능어뿐이면 빈 문장 = 필터만 질의(검토 S3, 평가 세트 sit-001). */
    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = '|', textBlock = """
            누가 넘어진 영상
            두 사람이 넘어진
            누군가 소파 위에 있는
            혹시 고양이가 소파에 있던 거
            고양이 두 마리
            어떤 사람이 쓰러진 장면
            다 넘어진 거 보여줘
            몇 명이 머문 장면
            어디서 넘어졌지
            """)
    void functionWordsLeftAfterTheConditionsAreDropped(String query) {
        ParsedQuery p = parse(query);
        assertThat(p.hasEventConditions()).as(query).isTrue();
        assertThat(p.text()).as(query).isEmpty();
        assertThat(p.filterOnly()).as(query).isTrue();
    }

    @Test
    void furnitureWithAPositionBecomesAPlace() {
        assertThat(parse("소파 위에 있는 고양이")).satisfies(p -> {
            assertThat(p.places()).containsExactly(place(57, "ON"));
            assertThat(p.subjects()).containsExactly("cat");
            assertThat(p.text()).isEmpty();
        });
        assertThat(parse("TV 앞에서 넘어진 사람")).satisfies(p -> {
            assertThat(p.places()).containsExactly(place(62, "IN_FRONT"));
            assertThat(p.types()).containsExactly("FALL");
            assertThat(p.text()).isEmpty();
        });
        assertThat(parse("티비앞에서 쓰러짐").places()).containsExactly(place(62, "IN_FRONT"));   // 붙여 써도
        assertThat(parse("침대위").places()).containsExactly(place(59, "ON"));
        assertThat(parse("밤에 침대 근처에 있던 사람")).satisfies(p -> {
            assertThat(p.places()).containsExactly(place(59, null));     // 근처 = 관계 무관
            assertThat(p.hoursKst()).isNotNull();
            assertThat(p.text()).isEmpty();
        });
        assertThat(parse("소파에서 미끄러짐")).satisfies(p -> {
            assertThat(p.places()).containsExactly(place(57, null));
            assertThat(p.text()).isEqualTo("미끄러짐");
        });
        assertThat(parse("냉장고 앞이나 식탁 위").places()).containsExactly(place(60, "ON"), place(72, null));
        assertThat(parse("쇼파 앞 의자").places()).containsExactly(place(56, null), place(57, "IN_FRONT"));
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = '|', textBlock = """
            빨간 옷 입은 사람
            TV를 보는 사람
            침대보를 정리
            아빠랑 아들 함께 있는 장면
            낯선 사람이 들고 간 가방
            가방 든 사람
            """)
    void wordsThatAreNotConditionsLeaveTheQueryAsItWas(String query) {
        ParsedQuery p = parse(query, "아빠", "아들");
        assertThat(p.hasEventConditions()).as(query).isFalse();
        assertThat(p).isEqualTo(new QueryParser().parse(query, REF, List.of("아빠", "아들")));   // 이 기능 이전과 같다
    }

    @Test
    void timeAndNamesComeFirstThenConditions() {
        ParsedQuery p = parse("어제 엄마가 넘어진 영상", "엄마");
        assertThat(p.hasDateRange()).isTrue();
        assertThat(p.people()).containsExactly("엄마");
        assertThat(p.types()).containsExactly("FALL");
        assertThat(p.text()).isEmpty();
        assertThat(p.filterOnly()).isTrue();

        ParsedQuery stay = parse("어제 강아지가 침대 위에서 오래 머문 장면");
        assertThat(stay.types()).containsExactly("LOITERING");
        assertThat(stay.subjects()).containsExactly("dog");
        assertThat(stay.places()).containsExactly(place(59, "ON"));
        assertThat(stay.text()).isEmpty();
    }

    /** 규칙 결과는 이미 검증기의 정규형 — 계약(QueryInterpreterContract: normalized == parsed)과 같은 성질. */
    @Test
    void ruleConditionsAreAlreadyValid() {
        InterpretationValidator validator = new InterpretationValidator();
        for (String q : List.of("소파 위에 있는 고양이", "TV 앞에서 넘어진 사람", "낯선 사람", "어제 강아지가 침대 위에서 오래 머문 장면",
                "들어와서 넘어진", "오래 머물다 나간", "넘어지거나 나간", "누가 넘어진 영상", "두 사람이 넘어진", "12시 넘어서 들어온 사람")) {
            QueryContext ctx = new QueryContext(q, REF, List.of());
            Interpretation r = rule.interpret(ctx);
            InterpretationValidator.Result checked = validator.validate(ctx, r);
            assertThat(checked.valid()).as(q).isTrue();
            assertThat(checked.dropped()).as(q).isZero();
            assertThat(checked.normalized()).as(q).isEqualTo(r.parsed());
        }
    }
}
