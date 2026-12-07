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
        for (String q : List.of("소파 위에 있는 고양이", "TV 앞에서 넘어진 사람", "낯선 사람", "어제 강아지가 침대 위에서 오래 머문 장면")) {
            QueryContext ctx = new QueryContext(q, REF, List.of());
            Interpretation r = rule.interpret(ctx);
            InterpretationValidator.Result checked = validator.validate(ctx, r);
            assertThat(checked.valid()).as(q).isTrue();
            assertThat(checked.dropped()).as(q).isZero();
            assertThat(checked.normalized()).as(q).isEqualTo(r.parsed());
        }
    }
}
