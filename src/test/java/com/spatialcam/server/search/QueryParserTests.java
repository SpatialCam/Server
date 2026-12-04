package com.spatialcam.server.search;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * rag_design 8.1 표 — 기준 시각 2026-11-25(수) 21:00 KST. 순수 단위 테스트. 날짜 범위는 [from, to) KST.
 */
class QueryParserTests {

    /** 2026-11-25 수요일 21:00 KST. */
    static final Instant REF = OffsetDateTime.parse("2026-11-25T21:00:00+09:00").toInstant();

    private final QueryParser parser = new QueryParser();

    /** 날짜 표현 → [from, to) (KST 날짜, 00:00 기준), 남는 문장. */
    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = '|', textBlock = """
            어제 엄마가 넘어진 영상     | 2026-11-24 | 2026-11-25 | 엄마가 넘어진 영상
            오늘 넘어진 사람            | 2026-11-25 | 2026-11-26 | 넘어진 사람
            그제 나간 사람              | 2026-11-23 | 2026-11-24 | 나간 사람
            그저께 넘어짐               | 2026-11-23 | 2026-11-24 | 넘어짐
            엊그제 넘어짐               | 2026-11-23 | 2026-11-25 | 넘어짐
            3일 전에 넘어진             | 2026-11-22 | 2026-11-23 | 넘어진
            이틀 전 넘어진              | 2026-11-23 | 2026-11-24 | 넘어진
            이번 주 넘어진              | 2026-11-23 | 2026-11-30 | 넘어진
            이번주 넘어진               | 2026-11-23 | 2026-11-30 | 넘어진
            지난주에 넘어진             | 2026-11-16 | 2026-11-23 | 넘어진
            저번 주 넘어진              | 2026-11-16 | 2026-11-23 | 넘어진
            이번 달 넘어진              | 2026-11-01 | 2026-12-01 | 넘어진
            지난달 넘어진               | 2026-10-01 | 2026-11-01 | 넘어진
            월요일에 나간 사람          | 2026-11-23 | 2026-11-24 | 나간 사람
            수요일 나간 사람            | 2026-11-25 | 2026-11-26 | 나간 사람
            목요일 나간 사람            | 2026-11-19 | 2026-11-20 | 나간 사람
            지난 월요일 나간 사람       | 2026-11-23 | 2026-11-24 | 나간 사람
            지난 수요일 나간 사람       | 2026-11-18 | 2026-11-19 | 나간 사람
            이번 금요일                 | 2026-11-27 | 2026-11-28 | ''
            지난주 월요일 나간 사람     | 2026-11-16 | 2026-11-17 | 나간 사람
            이번 주 화요일              | 2026-11-24 | 2026-11-25 | ''
            11월 3일 넘어진 영상        | 2026-11-03 | 2026-11-04 | 넘어진 영상
            11월3일 넘어진 영상         | 2026-11-03 | 2026-11-04 | 넘어진 영상
            11/25 넘어진                | 2026-11-25 | 2026-11-26 | 넘어진
            12/30 넘어진                | 2025-12-30 | 2025-12-31 | 넘어진
            12월 1일 넘어진             | 2025-12-01 | 2025-12-02 | 넘어진
            어제랑 오늘 넘어진          | 2026-11-24 | 2026-11-26 | 넘어진
            """)
    void dateExpressions(String query, String fromDay, String toDay, String rest) {
        ParsedQuery p = parser.parse(query, REF);

        assertThat(p.fromKst()).isEqualTo(kst(fromDay));
        assertThat(p.toKst()).isEqualTo(kst(toDay));
        assertThat(p.hoursKst()).isNull();
        assertThat(p.text()).isEqualTo(rest);
    }

    /** 시간대 → KST 시 목록. 날짜 없이 시간대만이면 날짜 제한 없음. */
    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = '|', textBlock = """
            새벽에 돌아다닌 강아지      | 0,1,2,3,4,5                         | 돌아다닌 강아지
            아침 넘어진                 | 6,7,8,9                             | 넘어진
            오전에 나간                 | 0,1,2,3,4,5,6,7,8,9,10,11           | 나간
            점심 넘어진                 | 11,12,13                            | 넘어진
            오후 나간                   | 12,13,14,15,16,17                   | 나간
            저녁에 머문                 | 18,19,20,21                         | 머문
            밤에 머문                   | 20,21,22,23                         | 머문
            한밤중에 나간               | 0,1,2                               | 나간
            아침이나 저녁               | 6,7,8,9,18,19,20,21                 | ''
            오후 3시쯤 앉아 있던 사람   | 14,15                               | 앉아 있던 사람
            오전 9시 넘어진             | 8,9                                 | 넘어진
            오전 12시                   | 0,23                                | ''
            오후 12시                   | 11,12                               | ''
            밤 12시쯤                   | 0,23                                | ''
            밤 1시                      | 0,1                                 | ''
            밤 11시                     | 22,23                               | ''
            저녁 7시에 나간             | 18,19                               | 나간
            점심 1시                    | 12,13                               | ''
            새벽 4시                    | 3,4                                 | ''
            7시쯤 나간                  | 6,7,18,19                           | 나간
            15시 넘어진                 | 14,15                               | 넘어진
            0시                         | 0,23                                | ''
            24시                        | 0,23                                | ''
            """)
    void timeOfDayExpressions(String query, String hours, String rest) {
        ParsedQuery p = parser.parse(query, REF);

        assertThat(p.hasDateRange()).isFalse();
        assertThat(p.hoursList()).containsExactlyElementsOf(
                java.util.Arrays.stream(hours.split(",")).map(Integer::valueOf).sorted().toList());
        assertThat(p.text()).isEqualTo(rest);
    }

    @Test
    void dateTimesTimeOfDayIsAProduct() {
        ParsedQuery p = parser.parse("어제 저녁 넘어진 사람", REF);
        assertThat(p.fromKst()).isEqualTo(kst("2026-11-24"));
        assertThat(p.toKst()).isEqualTo(kst("2026-11-25"));
        assertThat(p.hoursList()).containsExactly(18, 19, 20, 21);
        assertThat(p.text()).isEqualTo("넘어진 사람");

        ParsedQuery q = parser.parse("지난주 월요일 새벽에 나간 사람", REF);
        assertThat(q.fromKst()).isEqualTo(kst("2026-11-16"));
        assertThat(q.toKst()).isEqualTo(kst("2026-11-17"));
        assertThat(q.hoursList()).containsExactly(0, 1, 2, 3, 4, 5);
        assertThat(q.text()).isEqualTo("나간 사람");

        ParsedQuery glued = parser.parse("어제저녁 넘어진", REF);   // 붙여 써도
        assertThat(glued.fromKst()).isEqualTo(kst("2026-11-24"));
        assertThat(glued.hoursList()).containsExactly(18, 19, 20, 21);
        assertThat(glued.text()).isEqualTo("넘어진");
    }

    @Test
    void recentMeansTheLastSevenDays() {
        ParsedQuery p = parser.parse("최근 넘어진 사람", REF);
        assertThat(p.from()).isEqualTo(REF.minus(Duration.ofDays(7)));
        assertThat(p.to()).isEqualTo(REF);
        assertThat(p.text()).isEqualTo("넘어진 사람");
        assertThat(parser.parse("요즘", REF).from()).isEqualTo(REF.minus(Duration.ofDays(7)));
    }

    @Test
    void midnightBoundariesFollowSeoulTime() {
        Instant justAfterMidnight = OffsetDateTime.parse("2026-11-26T00:00:30+09:00").toInstant();   // UTC 로는 11-25
        assertThat(parser.parse("어제", justAfterMidnight).fromKst()).isEqualTo(kst("2026-11-25"));
        assertThat(parser.parse("오늘", justAfterMidnight).fromKst()).isEqualTo(kst("2026-11-26"));

        Instant justBeforeMidnight = OffsetDateTime.parse("2026-11-25T23:59:59+09:00").toInstant();
        assertThat(parser.parse("오늘", justBeforeMidnight).toKst()).isEqualTo(kst("2026-11-26"));

        Instant monday = OffsetDateTime.parse("2026-11-23T00:00:00+09:00").toInstant();             // 월요일 00:00
        ParsedQuery thisWeek = parser.parse("이번 주", monday);
        assertThat(thisWeek.fromKst()).isEqualTo(kst("2026-11-23"));
        assertThat(parser.parse("월요일", monday).fromKst()).isEqualTo(kst("2026-11-23"));        // 오늘 포함
        assertThat(parser.parse("지난 월요일", monday).fromKst()).isEqualTo(kst("2026-11-16"));   // 오늘 제외

        Instant newYear = OffsetDateTime.parse("2027-01-01T09:00:00+09:00").toInstant();
        assertThat(parser.parse("12/31", newYear).fromKst()).isEqualTo(kst("2026-12-31"));        // 미래 → 작년
        assertThat(parser.parse("지난달", newYear).fromKst()).isEqualTo(kst("2026-12-01"));
    }

    @Test
    void leapDayIsADateOnlyWhenItExists() {
        Instant in2029 = OffsetDateTime.parse("2029-03-01T12:00:00+09:00").toInstant();
        assertThat(parser.parse("2월 29일", in2029).fromKst()).isEqualTo(kst("2028-02-29"));   // 2029 엔 없음 → 2028
        Instant in2028 = OffsetDateTime.parse("2028-03-01T12:00:00+09:00").toInstant();
        assertThat(parser.parse("2/29", in2028).fromKst()).isEqualTo(kst("2028-02-29"));
    }

    /** 성립하지 않는 날짜·시각과 시간이 아닌 낱말은 시간 조건으로 잡지 않고 문장에 남긴다(400 아님). */
    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = '|', textBlock = """
            빨간 옷 입은 사람
            2월 30일 넘어진
            13/1 넘어진
            1/2/3 넘어진
            25시 넘어진
            3시간 동안 앉아 있던 사람
            밤색 옷 입은 사람
            알밤 줍는 사람
            그제서야 나간 사람
            0일 전 넘어진
            """)
    void notTimeExpressions(String query) {
        ParsedQuery p = parser.parse(query, REF);

        assertThat(p.hasTimeCondition()).as("no time condition").isFalse();
        assertThat(p.text()).isEqualTo(query);
        assertThat(p.filterOnly()).isFalse();
    }

    @Test
    void onlyTimeMeansFilterOnly() {
        ParsedQuery p = parser.parse("어제 저녁", REF);
        assertThat(p.filterOnly()).isTrue();
        assertThat(p.text()).isEmpty();
        assertThat(p.hasTimeCondition()).isTrue();

        assertThat(parser.parse("  ", REF).filterOnly()).isTrue();
        assertThat(parser.parse("새벽", REF).hasDateRange()).isFalse();
    }

    @Test
    void injectedClockIsTheDefaultReference() {
        QueryParser fixed = new QueryParser(Clock.fixed(REF, ZoneOffset.UTC));
        assertThat(fixed.parse("어제").fromKst()).isEqualTo(kst("2026-11-24"));
    }

    @Test
    void interpretedValuesAreInSeoulOffsetAndToStringHidesTheText() {
        ParsedQuery p = parser.parse("어제 엄마가 넘어진 영상", REF);
        assertThat(p.fromKst()).hasToString("2026-11-24T00:00+09:00");
        assertThat(p.hoursList()).isNull();
        assertThat(p.toString()).doesNotContain("엄마").contains("textLength=10");
    }

    /** 긴 입력에서도 선형 — 정규식 폭주(ReDoS) 없음. 길이 상한(200자)은 컨트롤러가 건다. */
    @Test
    void longInputsStayLinear() {
        List<String> nasty = List.of(
                "1/".repeat(50_000),
                "어제 ".repeat(20_000),
                "1".repeat(100_000) + "시",
                "지난 ".repeat(30_000) + "월요일",
                "밤".repeat(100_000),
                " ".repeat(100_000) + "월 일");
        assertTimeoutPreemptively(Duration.ofSeconds(5), () -> {
            for (String s : nasty) {
                parser.parse(s, REF);
            }
        });
    }

    // ---------------------------------------------------------------- 리뷰(dc02e86) 반영

    /**
     * must-fix: 하루짜리 날짜 × 시각 하나 → 시 목록이 아니라 [시각−1h, 시각+1h) 창. 자정을 넘는 창(밤 12시·밤 1시·0시)이 날짜와
     * 하루 어긋나지 않아야 한다. hours 는 null(창이 기간에 들어감).
     */
    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = '|', textBlock = """
            어제 밤 1시 넘어진          | 2026-11-25T00:00 | 2026-11-25T02:00 | 넘어진
            어제 밤 12시쯤              | 2026-11-24T23:00 | 2026-11-25T01:00 | ''
            토요일 밤 12시              | 2026-11-21T23:00 | 2026-11-22T01:00 | ''
            어제 0시                    | 2026-11-23T23:00 | 2026-11-24T01:00 | ''
            어제 24시                   | 2026-11-24T23:00 | 2026-11-25T01:00 | ''
            어제 자정                   | 2026-11-24T23:00 | 2026-11-25T01:00 | ''
            어제 한밤중에 나간          | 2026-11-25T00:00 | 2026-11-25T03:00 | 나간
            어제 오후 3시쯤 앉아 있던   | 2026-11-24T14:00 | 2026-11-24T16:00 | 앉아 있던
            어제 저녁 7시               | 2026-11-24T18:00 | 2026-11-24T20:00 | ''
            11월 3일 새벽 2시           | 2026-11-03T01:00 | 2026-11-03T03:00 | ''
            """)
    void singleDayWithOneClockNarrowsTheWindow(String query, String from, String to, String rest) {
        ParsedQuery p = parser.parse(query, REF);

        assertThat(p.fromKst()).isEqualTo(OffsetDateTime.parse(from + ":00+09:00"));
        assertThat(p.toKst()).isEqualTo(OffsetDateTime.parse(to + ":00+09:00"));
        assertThat(p.hoursKst()).isNull();
        assertThat(p.text()).isEqualTo(rest);
        assertThat(p.hasTimeCondition()).isTrue();
    }

    /** 창으로 못 줄이는 경우는 날짜 ∧ 시 목록(곱): 여러 날, 시간대 단어, 오전·오후 미정 시각. */
    @Test
    void otherCombinationsStayADateRangeTimesAnHourList() {
        ParsedQuery week = parser.parse("지난주 저녁 7시", REF);
        assertThat(week.fromKst()).isEqualTo(kst("2026-11-16"));
        assertThat(week.toKst()).isEqualTo(kst("2026-11-23"));
        assertThat(week.hoursList()).containsExactly(18, 19);

        ParsedQuery ambiguous = parser.parse("어제 7시", REF);
        assertThat(ambiguous.fromKst()).isEqualTo(kst("2026-11-24"));
        assertThat(ambiguous.hoursList()).containsExactly(6, 7, 18, 19);

        ParsedQuery evening = parser.parse("어제 밤", REF);
        assertThat(evening.fromKst()).isEqualTo(kst("2026-11-24"));
        assertThat(evening.hoursList()).containsExactly(20, 21, 22, 23);

        assertThat(parser.parse("자정", REF).hoursList()).containsExactly(0, 23);
        assertThat(parser.parse("한밤중 2시", REF).hoursList()).containsExactly(1, 2);
    }

    /** should-fix: 조사·문장부호·접속어만 남으면 필터만 질의. */
    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = '|', textBlock = """
            오늘은
            어제 저녁엔
            어제?
            오늘도
            오늘의
            어제랑 오늘
            어제하고 오늘
            """)
    void particlesAndPunctuationAloneMeanFilterOnly(String query) {
        ParsedQuery p = parser.parse(query, REF);
        assertThat(p.filterOnly()).as(p.text()).isTrue();
        assertThat(p.hasDateRange()).isTrue();
    }

    /** should-fix: NFKC + Unicode 공백 — NBSP, 전각 숫자·공백도 같은 규칙. */
    @Test
    void unicodeSpacesAndFullWidthDigitsAreNormalized() {
        assertThat(parser.parse("오후 3시", REF).hoursList()).containsExactly(14, 15);
        assertThat(parser.parse("오후 ３시", REF).hoursList()).containsExactly(14, 15);
        assertThat(parser.parse("３시", REF).hoursList()).containsExactly(2, 3, 14, 15);
        ParsedQuery wide = parser.parse("어제　넘어진", REF);
        assertThat(wide.fromKst()).isEqualTo(kst("2026-11-24"));
        assertThat(wide.text()).isEqualTo("넘어진");
        assertThat(parser.parse("１１／３", REF).fromKst()).isEqualTo(kst("2026-11-03"));
    }

    @Test
    void moreDayWordsAndNotDayWords() {
        ParsedQuery eot = parser.parse("엊그저께 넘어진", REF);
        assertThat(eot.fromKst()).isEqualTo(kst("2026-11-23"));
        assertThat(eot.toKst()).isEqualTo(kst("2026-11-25"));
        assertThat(parser.parse("그제야 나간 사람", REF).hasTimeCondition()).isFalse();
        assertThat(parser.parse("저녁밥 먹다 넘어진", REF).hasTimeCondition()).isFalse();
        assertThat(parser.parse("아침식사 중", REF).hasTimeCondition()).isFalse();
    }

    @Test
    void weekends() {
        ParsedQuery last = parser.parse("지난 주말에 넘어진", REF);       // 수요일 기준 지난 토·일
        assertThat(last.fromKst()).isEqualTo(kst("2026-11-21"));
        assertThat(last.toKst()).isEqualTo(kst("2026-11-23"));
        assertThat(last.text()).isEqualTo("넘어진");
        ParsedQuery thisOne = parser.parse("이번 주말", REF);
        assertThat(thisOne.fromKst()).isEqualTo(kst("2026-11-28"));
        assertThat(thisOne.toKst()).isEqualTo(kst("2026-11-30"));
        assertThat(parser.parse("주말", REF).fromKst()).isEqualTo(kst("2026-11-21"));   // 가장 최근
        Instant sunday = OffsetDateTime.parse("2026-11-29T10:00:00+09:00").toInstant();
        assertThat(parser.parse("주말", sunday).fromKst()).isEqualTo(kst("2026-11-28"));  // 오늘 포함
        assertThat(parser.parse("지난주 넘어진", REF).toKst()).isEqualTo(kst("2026-11-23"));   // 주(?!말) 회귀 없음
    }

    /** 시간대 단어와 맞지 않는 시각은 시간대 단어를 버리고 시각만으로. */
    @Test
    void mismatchedPeriodWordsFallBackToTheClock() {
        assertThat(parser.parse("오전 13시", REF).hoursList()).containsExactly(12, 13);
        assertThat(parser.parse("아침 12시", REF).hoursList()).containsExactly(0, 11, 12, 23);   // 오전·오후 미정
        assertThat(parser.parse("저녁 12시", REF).hoursList()).containsExactly(0, 23);           // 밤 12시와 같게
        assertThat(parser.parse("오후 15시", REF).hoursList()).containsExactly(14, 15);
    }

    /** 시 목록이 하루 전체면 시간 조건이 아니다(완화 임계 τ′ 오적용 방지). */
    @Test
    void wholeDayOfHoursIsNoCondition() {
        ParsedQuery p = parser.parse("오전 오후 저녁 밤", REF);
        assertThat(p.hoursKst()).isNull();
        assertThat(p.hasTimeCondition()).isFalse();
        assertThat(parser.parse("오전이나 오후", REF).hoursList()).hasSize(18);   // 오후 = 12–18시(8.1) → 0–17시, 조건 유지
    }

    /** 2월 29일 = 오늘 이전의 가장 최근 2월 29일(직전 윤년까지). */
    @Test
    void leapDaySearchesBackToThePreviousLeapYear() {
        Instant in2031 = OffsetDateTime.parse("2031-03-01T12:00:00+09:00").toInstant();
        assertThat(parser.parse("2월 29일", in2031).fromKst()).isEqualTo(kst("2028-02-29"));
        Instant beforeLeapDay = OffsetDateTime.parse("2028-02-28T12:00:00+09:00").toInstant();
        assertThat(parser.parse("2/29", beforeLeapDay).fromKst()).isEqualTo(kst("2024-02-29"));   // 올해 것은 아직 미래
    }

    // ---------------------------------------------------------------- 리뷰(edbbafd·ef595ce) 반영

    /** "어젯밤"·"간밤"·"지난밤" = 어제 + 밤. 시각이 붙으면 하루 ∧ 시각 창 규칙(밤 1시 = 다음날 새벽). */
    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = '|', textBlock = """
            어젯밤 넘어진 사람      | 넘어진 사람
            어젯 밤 넘어진 사람     | 넘어진 사람
            간밤에 넘어진 사람      | 넘어진 사람
            지난밤 넘어진 사람      | 넘어진 사람
            지난 밤에 넘어진 사람   | 넘어진 사람
            """)
    void lastNightIsYesterdayEvening(String query, String rest) {
        ParsedQuery p = parser.parse(query, REF);
        assertThat(p.fromKst()).isEqualTo(kst("2026-11-24"));
        assertThat(p.toKst()).isEqualTo(kst("2026-11-25"));
        assertThat(p.hoursList()).containsExactly(20, 21, 22, 23);
        assertThat(p.text()).isEqualTo(rest);
    }

    @Test
    void lastNightWithAClockUsesTheWindow() {
        ParsedQuery p = parser.parse("어젯밤 1시", REF);
        assertThat(p.fromKst()).isEqualTo(OffsetDateTime.parse("2026-11-25T00:00:00+09:00"));
        assertThat(p.toKst()).isEqualTo(OffsetDateTime.parse("2026-11-25T02:00:00+09:00"));
        assertThat(p.hoursKst()).isNull();
        assertThat(parser.parse("지난 밤색 옷", REF).hasTimeCondition()).isFalse();   // 밤색은 시간이 아니다
        assertThat(parser.parse("시간밤", REF).hasDateRange()).isFalse();            // "간" 이 다른 낱말에 붙음
    }

    /** NFKC 를 쓰지 않는다 — 호환 자모는 그대로, 자모가 붙은 시간 단어는 시간 표현이 아니다. */
    @Test
    void compatibilityJamoStayAsTheyAre() {
        assertThat(parser.parse("ㅋㅋ 넘어진", REF).text()).isEqualTo("ㅋㅋ 넘어진");
        assertThat(parser.parse("ㄱㅏ방 든 사람", REF).text()).isEqualTo("ㄱㅏ방 든 사람");
        ParsedQuery glued = parser.parse("ㅎ어제 넘어진", REF);
        assertThat(glued.hasDateRange()).isFalse();
        assertThat(glued.text()).isEqualTo("ㅎ어제 넘어진");
    }

    /** 접속어는 지운 시간 표현에 바로 붙은 것만 — 따로 떨어진 낱말은 이름일 수 있다. */
    @Test
    void onlyConnectivesGluedToATimeExpressionAreRemoved() {
        assertThat(parser.parse("아침이나 저녁", REF).text()).isEmpty();
        assertThat(parser.parse("어제랑 오늘 넘어진", REF).text()).isEqualTo("넘어진");
        ParsedQuery name = parser.parse("어제 이나 넘어진 영상", REF);   // "이나" 는 사람 이름
        assertThat(name.text()).isEqualTo("이나 넘어진 영상");
        assertThat(parser.parse("이나", REF).filterOnly()).isFalse();
        assertThat(parser.parse("어제 하고 오늘", REF).text()).isEqualTo("하고");
        assertThat(parser.parse("어제나간 사람", REF).hasDateRange()).isTrue();      // "나간" 의 나는 접속어가 아님
        assertThat(parser.parse("어제나간 사람", REF).text()).isEqualTo("나간 사람");
    }

    /** 이름이 될 수 없는 접속어(그리고·또는·및·아니면·혹은)는 떨어져 있어도 지운다. 이름일 수 있는 것은 붙은 경우만(위 테스트). */
    @Test
    void functionWordConnectivesAreRemovedEvenWhenStandalone() {
        assertThat(parser.parse("어제 그리고 오늘", REF).filterOnly()).isTrue();
        assertThat(parser.parse("어제 또는 그제", REF).filterOnly()).isTrue();
        assertThat(parser.parse("어제 아니면 오늘", REF).filterOnly()).isTrue();
        assertThat(parser.parse("넘어진 사람 및 쓰러진 사람", REF).text()).isEqualTo("넘어진 사람 쓰러진 사람");
        assertThat(parser.parse("그리고는 나갔다", REF).text()).isEqualTo("그리고는 나갔다");   // 낱말 전체가 같을 때만
    }

    @Test
    void lastNightGuardsAgainstChestnutColorSymmetrically() {
        assertThat(parser.parse("간밤색 옷", REF).hasTimeCondition()).isFalse();
        assertThat(parser.parse("어젯밤색 옷", REF).hasDateRange()).isFalse();
    }

    private static OffsetDateTime kst(String day) {
        return OffsetDateTime.parse(day + "T00:00:00+09:00");
    }

    // ---------------------------------------------------------------- 사람 이름 (6-3 A)

    static final Instant NAME_REF = Instant.parse("2026-11-25T12:00:00Z");   // 수요일 21:00 KST

    /** 함께(사용자 결정 12-04): 이름 2개 이상 + 떨어진 함께·같이·둘이 → ALL, 그 낱말은 문장에서 빠진다. 아니면 ANY. */
    @Test
    void togetherWordsWithTwoOrMoreNamesRequireEveryone() {
        ParsedQuery p = withNames("아빠랑 아들 함께", "아빠", "아들");
        assertThat(p.people()).containsExactly("아빠", "아들");
        assertThat(p.peopleMode()).isEqualTo(ParsedQuery.PeopleMode.ALL);
        assertThat(p.text()).isEmpty();
        assertThat(p.filterOnly()).isTrue();

        assertThat(withNames("아빠랑 아들 같이 있는 장면", "아빠", "아들")).satisfies(q -> {
            assertThat(q.peopleMode()).isEqualTo(ParsedQuery.PeopleMode.ALL);
            assertThat(q.text()).isEqualTo("장면");
        });
        assertThat(withNames("어제 엄마 아빠 둘이서 넘어짐", "엄마", "아빠").peopleMode())
                .isEqualTo(ParsedQuery.PeopleMode.ALL);
        assertThat(withNames("엄마 아빠 다같이", "엄마", "아빠").peopleMode()).isEqualTo(ParsedQuery.PeopleMode.ALL);
    }

    @Test
    void withoutATogetherWordOrWithOneNameItStaysAny() {
        assertThat(withNames("아빠랑 아들", "아빠", "아들").peopleMode()).isEqualTo(ParsedQuery.PeopleMode.ANY);
        ParsedQuery one = withNames("엄마 누구랑 같이", "엄마");
        assertThat(one.peopleMode()).isEqualTo(ParsedQuery.PeopleMode.ANY);
        assertThat(one.text()).isEqualTo("누구랑 같이");                          // 한 사람이면 문장에 남는다
        ParsedQuery glued = withNames("엄마 아빠 같이하다", "엄마", "아빠");       // 낱말 전체가 맞아야 한다
        assertThat(glued.peopleMode()).isEqualTo(ParsedQuery.PeopleMode.ANY);
        assertThat(glued.text()).isEqualTo("같이하다");
        assertThat(new ParsedQuery(null, null, null, "", List.of("엄마"), ParsedQuery.PeopleMode.ALL).peopleMode())
                .isEqualTo(ParsedQuery.PeopleMode.ANY);                         // 한 사람의 ALL = ANY(정규화)
    }

    private static ParsedQuery withNames(String q, String... names) {
        return new QueryParser().parse(q, NAME_REF, List.of(names));
    }

    @Test
    void namesAreFoundAndRemovedFromTheSentence() {
        ParsedQuery p = withNames("엄마 넘어진 사람", "엄마", "아빠");
        assertThat(p.people()).containsExactly("엄마");
        assertThat(p.text()).isEqualTo("넘어진 사람");
    }

    @Test
    void anAttachedParticleGoesWithTheName() {
        assertThat(withNames("엄마가 넘어짐", "엄마").text()).isEqualTo("넘어짐");
        assertThat(withNames("아빠랑 민수한테 간 강아지", "아빠", "민수").people()).containsExactly("아빠", "민수");
        assertThat(withNames("아빠랑 민수한테 간 강아지", "아빠", "민수").text()).isEqualTo("간 강아지");
    }

    @Test
    void longerNamesWinAndNamesInsideOtherWordsAreNotNames() {
        assertThat(withNames("엄마친구 넘어짐", "엄마", "엄마친구").people()).containsExactly("엄마친구");
        assertThat(withNames("민트색 옷", "민").people()).isEmpty();               // 뒤가 다른 낱말
        assertThat(withNames("할엄마 넘어짐", "엄마").people()).isEmpty();          // 앞이 다른 낱말
        assertThat(withNames("할엄마 넘어짐", "엄마").text()).isEqualTo("할엄마 넘어짐");
    }

    @Test
    void namesComeInQueryOrderOnceWithTimeExpressions() {
        ParsedQuery p = withNames("어제 저녁 아빠랑 엄마 그리고 아빠", "엄마", "아빠");
        assertThat(p.people()).containsExactly("아빠", "엄마");
        assertThat(p.filterOnly()).isTrue();                                        // 이름·시간뿐 → 필터만 질의
        assertThat(p.hasTimeCondition()).isTrue();
        assertThat(p.toString()).doesNotContain("엄마").doesNotContain("아빠");
    }

    @Test
    void timeExpressionsAreNotTakenByNames() {
        // 시간 표현이 먼저 — 이름 "오늘" 이 있어도 "오늘" 은 날짜
        ParsedQuery p = withNames("오늘 넘어진 사람", "오늘");
        assertThat(p.people()).isEmpty();
        assertThat(p.hasDateRange()).isTrue();
    }

    /** 검토 M1: \p{Z} 공백뿐인 이름(NBSP·U+2007·U+202F)은 빈 이름 — 빈 needle 로 무한 루프에 빠지지 않는다. */
    @Test
    void namesMadeOfUnicodeSpacesAreIgnoredAndTerminate() {
        ParsedQuery p = assertTimeoutPreemptively(Duration.ofSeconds(2),
                () -> withNames("어제 넘어진 사람", "\u00a0", "\u2007\u202f", " ", ""));
        assertThat(p.people()).isEmpty();
        assertThat(p.text()).isEqualTo("넘어진 사람");
    }

    /** 검토 S5: 조사 보강 — 하나 또는 둘 연쇄. */
    @Test
    void moreParticlesAndTwoInARowGoWithTheName() {
        assertThat(withNames("엄마한테도 간 강아지", "엄마").text()).isEqualTo("간 강아지");
        assertThat(withNames("아빠까지는 넘어짐", "아빠").text()).isEqualTo("넘어짐");
        assertThat(withNames("민수처럼 누운 사람", "민수").people()).containsExactly("민수");
        assertThat(withNames("지수만 나온 장면", "지수").text()).isEqualTo("나온 장면");
        assertThat(withNames("엄마로 보이는 사람", "엄마").people()).containsExactly("엄마");
        assertThat(withNames("엄마였다", "엄마").people()).isEmpty();               // 서술격은 한계(이름 아님)
        assertThat(withNames("엄마나 아빠가 넘어짐", "엄마", "아빠").people()).containsExactly("엄마", "아빠");   // 검토 S-3
        assertThat(withNames("엄마나 아빠가 넘어짐", "엄마", "아빠").text()).isEqualTo("넘어짐");
    }

    /** 검토 S-2·N-4: 질의 속 보이지 않는 글자, 대문자 질의(역방향). */
    @Test
    void invisibleCharactersAndUpperCaseQueriesStillFindNames() {
        assertThat(withNames("엄\u200b마 넘어짐", "엄마").people()).containsExactly("엄마");
        assertThat(withNames("JISU fell", "jisu").people()).containsExactly("jisu");
        assertThat(withNames("ＪＩＳＵ fell", "Jisu").people()).containsExactly("Jisu");
    }

    /** 검토 S6: 이름·질의 양쪽 NFC, 영문 대소문자 무시 — 결과의 이름은 등록된 표기 그대로. */
    @Test
    void namesMatchAcrossNormalizationFormsAndLetterCase() {
        String decomposed = java.text.Normalizer.normalize("엄마", java.text.Normalizer.Form.NFD);
        assertThat(withNames("엄마 넘어짐", decomposed).people()).containsExactly(decomposed);
        assertThat(withNames(decomposed + " 넘어짐", "엄마").people()).containsExactly("엄마");
        assertThat(withNames("jisu fell", "Jisu").people()).containsExactly("Jisu");
        assertThat(withNames("jisu fell", "Jisu").text()).isEqualTo("fell");
    }

    /** 프로필 삭제 시 수정본 정리(S-3): 검색과 같은 이름 규칙이되 시간 표현을 먼저 지우지 않는다. 한계도 고정한다. */
    @Test
    void mentionsUsesTheNameRuleOnFreeText() {
        assertThat(QueryParser.mentions("거실에서 엄마가 미끄러졌다", "엄마")).isTrue();
        assertThat(QueryParser.mentions("엄마한테도 알려야 함", "엄마")).isTrue();     // 조사 둘
        assertThat(QueryParser.mentions("어제 밤 JISU fell", "Jisu")).isTrue();        // 대소문자 무시
        assertThat(QueryParser.mentions("오늘이 생일인 사람", "오늘이")).isTrue();       // 시간 표현과 겹쳐도(검색과 달리) 찾는다
        assertThat(QueryParser.mentions("엄마친구가 왔다", "엄마")).isFalse();          // 다른 낱말의 일부
        assertThat(QueryParser.mentions("민트색 컵", "민")).isFalse();
        assertThat(QueryParser.mentions("어머니가 넘어졌다", "엄마")).isFalse();         // 한계: 다른 호칭
        assertThat(QueryParser.mentions("엄 마가 넘어졌다", "엄마")).isFalse();          // 한계: 띄어쓰기 변형
        assertThat(QueryParser.mentions(null, "엄마")).isFalse();
        assertThat(QueryParser.mentions("엄마", null)).isFalse();
    }

    @Test
    void withoutNamesNothingChanges() {
        assertThat(new QueryParser().parse("엄마 넘어진 사람", NAME_REF).people()).isEmpty();
        assertThat(new QueryParser().parse("엄마 넘어진 사람", NAME_REF).text()).isEqualTo("엄마 넘어진 사람");
    }
}
