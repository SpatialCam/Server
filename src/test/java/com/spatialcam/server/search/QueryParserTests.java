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
            어제랑 오늘 넘어진          | 2026-11-24 | 2026-11-26 | 랑 넘어진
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
            아침이나 저녁               | 6,7,8,9,18,19,20,21                 | 이나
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

    private static OffsetDateTime kst(String day) {
        return OffsetDateTime.parse(day + "T00:00:00+09:00");
    }
}
