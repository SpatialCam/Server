package com.spatialcam.server.search;

import java.time.Clock;
import java.time.DateTimeException;
import java.time.DayOfWeek;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.TemporalAdjusters;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.BiFunction;
import java.util.regex.MatchResult;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import org.springframework.stereotype.Component;

/**
 * 검색어 → 시간 조건 + 나머지 문장 (rag_design 8.1, 규칙 기반, Asia/Seoul). 임베딩은 '어제' 가 며칠인지 모르기 때문에
 * (프로토타입 핵심 발견) 시간은 규칙으로 뽑아 필터로 건다.
 *
 * <ul>
 *   <li><b>순수 함수</b>: 기준 시각을 인자로 받는다({@link #parse(String, Instant)}). 평가용 referenceTime 의 허용 여부
 *       (eval-mode)와 형식 오류(offset 없음 → 400)는 컨트롤러가 판단하고, 여기에는 이미 확정된 시각만 들어온다.
 *       {@link #parse(String)} 은 주입된 시계(운영: 현재 시각)를 쓴다.</li>
 *   <li><b>해석 못 하는 표현은 오류로 만들지 않는다</b>: 날짜로 성립하지 않는 것(2월 30일, 13/1, 25시)은 시간 조건이 아니라
 *       문장의 일부로 남는다 — 의미 검색에는 잡음 수준이고, 400 으로 거절하면 사용자가 무엇이 틀렸는지 알기 어렵다.
 *       해석한 결과는 응답의 interpreted 로 보여 주므로 사용자가 바로 확인한다(8.1).</li>
 *   <li>날짜 표현이 여럿이면 모두 덮는 범위(최소 시작 ~ 최대 끝), 시간대가 여럿이면 합집합. 날짜 × 시간대는 곱
 *       ("어제 저녁" = 어제 ∧ 18–22시).</li>
 *   <li>정규식은 모두 길이가 정해진 반복만 쓴다(중첩 수량자 없음) — 긴 입력에서도 선형. 길이 상한(200자)은 컨트롤러가 건다.</li>
 *   <li>로그를 쓰지 않는다 — 검색어는 사생활 정보다(12절).</li>
 * </ul>
 *
 * 규칙은 위에서부터 적용하고, 이미 다른 규칙이 차지한 글자는 다시 쓰지 않는다 → 긴 표현이 먼저("지난주 월요일" 이 "지난주"
 * 보다, "한밤중" 이 "밤" 보다, "오전 7시" 가 "오전" 보다).
 */
@Component
public class QueryParser {

    static final ZoneId KST = ZoneId.of("Asia/Seoul");

    /** 시간 표현 뒤에 붙는 말 — 함께 지운다("어제에", "3시쯤에", "저녁부터"). */
    private static final String TAIL = "(?:쯤|경)?(?:에는|에|부터|까지|동안|께)?";
    private static final String DOW = "([월화수목금토일])요일";
    private static final String THIS_WEEK = "이번\\s?주";
    private static final String LAST_WEEK = "(?:지난|저번)\\s?주";

    private final Clock clock;
    private final List<Rule> rules = new ArrayList<>();

    public QueryParser() {
        this(Clock.systemUTC());
    }

    QueryParser(Clock clock) {
        this.clock = clock;
        // ---- 날짜 (구체적인 것부터)
        rule("(" + THIS_WEEK + "|" + LAST_WEEK + ")\\s*" + DOW, (m, today) -> {
            LocalDate week = monday(today).minusWeeks(m.group(1).startsWith("이번") ? 0 : 1);
            return day(week.plusDays(dow(m.group(2)).getValue() - 1));
        });
        rule("(지난|저번|이번)\\s?" + DOW, (m, today) -> m.group(1).equals("이번")
                ? day(monday(today).plusDays(dow(m.group(2)).getValue() - 1))
                // 지난 X요일 = 오늘을 빼고 가장 최근의 X요일 (수요일에 "지난 월요일" = 이틀 전)
                : day(today.minusDays(1).with(TemporalAdjusters.previousOrSame(dow(m.group(2))))));
        rule("(?<!\\d)(\\d{1,2})\\s?월\\s?(\\d{1,2})\\s?일", (m, today) -> monthDay(m.group(1), m.group(2), today));
        rule("(?<![\\d/])(\\d{1,2})/(\\d{1,2})(?![\\d/])", (m, today) -> monthDay(m.group(1), m.group(2), today));
        rule("(?<!\\d)(\\d{1,3})\\s?일\\s?전", (m, today) -> daysAgo(Integer.parseInt(m.group(1)), today));
        rule("(하루|이틀|사흘|나흘)\\s?전", (m, today) -> daysAgo(switch (m.group(1)) {
            case "하루" -> 1;
            case "이틀" -> 2;
            case "사흘" -> 3;
            default -> 4;
        }, today));
        // 엊그제 = "어제와 그제" — 이틀 범위(그제 00:00 ~ 오늘 00:00)
        rule("엊그제", (m, today) -> days(today.minusDays(2), today));
        rule("그저께|그제(?!서야)", (m, today) -> day(today.minusDays(2)));
        rule("어제", (m, today) -> day(today.minusDays(1)));
        rule("오늘", (m, today) -> day(today));
        rule(THIS_WEEK, (m, today) -> days(monday(today), monday(today).plusWeeks(1)));
        rule(LAST_WEEK, (m, today) -> days(monday(today).minusWeeks(1), monday(today)));
        rule("이번\\s?달", (m, today) -> days(today.withDayOfMonth(1), today.withDayOfMonth(1).plusMonths(1)));
        rule("(?:지난|저번)\\s?달", (m, today) -> days(today.withDayOfMonth(1).minusMonths(1), today.withDayOfMonth(1)));
        rule("최근|요즘", (m, today) -> Optional.of(new Hit.Recent(Duration.ofDays(7))));
        rule(DOW, (m, today) -> day(today.with(TemporalAdjusters.previousOrSame(dow(m.group(1))))));
        // ---- 시(時) — 시간대 단어가 앞에 붙은 것부터. "3시간" 은 길이라 제외
        rule("(오전|오후|새벽|아침|점심|저녁|한밤중|밤)\\s?(\\d{1,2})\\s?시(?!간)", (m, today) ->
                hourOf(m.group(1), Integer.parseInt(m.group(2))));
        rule("(?<!\\d)(\\d{1,2})\\s?시(?!간)", (m, today) -> hourOf(null, Integer.parseInt(m.group(1))));
        // ---- 시간대
        rule("한밤중", (m, today) -> hours(0, 3));
        rule("새벽", (m, today) -> hours(0, 6));
        rule("아침", (m, today) -> hours(6, 10));
        rule("오전", (m, today) -> hours(0, 12));
        rule("점심", (m, today) -> hours(11, 14));
        rule("오후", (m, today) -> hours(12, 18));
        rule("저녁", (m, today) -> hours(18, 22));
        rule("밤(?![색나송톨])", (m, today) -> hours(20, 24));   // 밤색·밤나무·밤송이·밤톨은 시간이 아니다
    }

    /** 운영 경로: 주입된 시계(현재 시각) 기준. */
    public ParsedQuery parse(String query) {
        return parse(query, clock.instant());
    }

    /**
     * @param reference 상대 표현("어제", "최근")의 기준 시각 — 운영은 현재, 평가는 질의마다 고정한 referenceTime
     */
    public ParsedQuery parse(String query, Instant reference) {
        String q = query == null ? "" : query;
        LocalDate today = reference.atZone(KST).toLocalDate();
        boolean[] taken = new boolean[q.length()];
        Instant from = null;
        Instant to = null;
        Set<Integer> hours = null;
        for (Rule rule : rules) {
            Matcher m = rule.pattern.matcher(q);
            while (m.find()) {
                if (anyTaken(taken, m.start(), m.end()) || gluedToAWord(q, taken, m.start())) {
                    continue;
                }
                Optional<Hit> hit = rule.handler.apply(m.toMatchResult(), today);
                if (hit.isEmpty()) {
                    continue;   // 성립하지 않는 날짜·시각 → 문장으로 남긴다
                }
                for (int i = m.start(); i < m.end(); i++) {
                    taken[i] = true;
                }
                Hit h = hit.get();
                if (h instanceof Hit.Days d) {
                    Instant f = d.from().atStartOfDay(KST).toInstant();
                    Instant t = d.toExclusive().atStartOfDay(KST).toInstant();
                    from = from == null || f.isBefore(from) ? f : from;
                    to = to == null || t.isAfter(to) ? t : to;
                } else if (h instanceof Hit.Recent r) {
                    Instant f = reference.minus(r.window());
                    from = from == null || f.isBefore(from) ? f : from;
                    to = to == null || reference.isAfter(to) ? reference : to;
                } else if (h instanceof Hit.Hours hs) {
                    if (hours == null) {
                        hours = new TreeSet<>();
                    }
                    hours.addAll(hs.values());
                }
            }
        }
        StringBuilder rest = new StringBuilder(q.length());
        for (int i = 0; i < q.length(); i++) {
            rest.append(taken[i] ? ' ' : q.charAt(i));
        }
        String text = rest.toString().replaceAll("\\s+", " ").strip();
        return new ParsedQuery(from, to, hours == null ? null : new TreeSet<>(hours), text);
    }

    // ---------------------------------------------------------------- 규칙 보조

    private void rule(String regex, BiFunction<MatchResult, LocalDate, Optional<Hit>> handler) {
        rules.add(new Rule(Pattern.compile("(?:" + regex + ")" + TAIL), handler));
    }

    /**
     * 다른 낱말에 붙은 글자는 시간 표현이 아니다("알밤", "다음주" 의 "주" 등) — 바로 앞 글자가 한글·영문인데 그 글자가 다른 시간
     * 표현의 일부가 아니면 건너뛴다. 시간 표현끼리 붙여 쓴 "어제저녁" 은 앞의 "어제" 가 먼저 잡혀 있으므로 그대로 해석된다.
     */
    private static boolean gluedToAWord(String q, boolean[] taken, int start) {
        if (start == 0 || taken[start - 1]) {
            return false;
        }
        char before = q.charAt(start - 1);
        return (before >= '가' && before <= '힣') || (before >= 'ㄱ' && before <= 'ㅣ')
                || (before >= 'A' && before <= 'Z') || (before >= 'a' && before <= 'z');
    }

    private static boolean anyTaken(boolean[] taken, int start, int end) {
        for (int i = start; i < end; i++) {
            if (taken[i]) {
                return true;
            }
        }
        return false;
    }

    private static LocalDate monday(LocalDate d) {
        return d.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));
    }

    private static DayOfWeek dow(String ko) {
        return DayOfWeek.of("월화수목금토일".indexOf(ko) + 1);
    }

    private static Optional<Hit> day(LocalDate d) {
        return days(d, d.plusDays(1));
    }

    private static Optional<Hit> days(LocalDate from, LocalDate toExclusive) {
        return Optional.of(new Hit.Days(from, toExclusive));
    }

    private static Optional<Hit> daysAgo(int n, LocalDate today) {
        return n < 1 || n > 3650 ? Optional.empty() : day(today.minusDays(n));
    }

    /** M월 D일 · M/D: 올해, 오늘보다 미래면 작년. 그해에 없는 날짜(2월 30일, 평년 2월 29일)는 날짜가 아니다. */
    private static Optional<Hit> monthDay(String month, String dayOfMonth, LocalDate today) {
        int mo = Integer.parseInt(month);
        int d = Integer.parseInt(dayOfMonth);
        // 올해가 미래이거나 올해엔 없는 날짜(2월 29일)면 작년. 두 해 모두 아니면 날짜가 아니다(2월 30일, 13월)
        for (int year : new int[] {today.getYear(), today.getYear() - 1}) {
            try {
                LocalDate date = LocalDate.of(year, mo, d);
                if (!date.isAfter(today)) {
                    return day(date);
                }
            } catch (DateTimeException notADateThisYear) {
                // 다음(작년)으로
            }
        }
        return Optional.empty();
    }

    /** [startHour, endHour) 의 시 목록. */
    private static Optional<Hit> hours(int startHour, int endHour) {
        return Optional.of(new Hit.Hours(IntStream.range(startHour, endHour).boxed().collect(Collectors.toSet())));
    }

    /**
     * "N시(쯤)" = 그 시 ±1시간 → [N−1:00, N+1:00) → 시 목록 {N−1, N}(자정을 넘으면 23, 0).
     * 앞의 시간대 단어로 오전/오후를 정하고, 단어가 없는 1–12시는 오전·오후 둘 다(읽는 법을 확정할 수 없다 — 놓치는 것보다
     * 넓게 거는 쪽). 0–24 밖은 시각이 아니다.
     */
    private static Optional<Hit> hourOf(String period, int n) {
        if (n < 0 || n > 24) {
            return Optional.empty();
        }
        List<Integer> clock24 = new ArrayList<>();
        int h = n % 24;
        if (period == null) {
            if (n == 0 || n == 24 || n > 12) {
                clock24.add(h);
            } else {
                clock24.add(n % 12);         // 오전 (12시 → 0시)
                clock24.add(n % 12 + 12);    // 오후 (12시 → 12시)
            }
        } else {
            clock24.add(switch (period) {
                case "오전", "새벽", "아침", "한밤중" -> n == 12 ? 0 : h;
                case "오후", "점심" -> n < 12 ? n + 12 : h;          // 점심 1시 = 13시, 오후 12시 = 12시
                case "저녁" -> n < 12 ? n + 12 : h;
                case "밤" -> n == 12 || n == 24 ? 0 : (n <= 5 ? n : (n < 12 ? n + 12 : h));   // 밤 1시 = 새벽 1시
                default -> h;
            });
        }
        Set<Integer> out = new TreeSet<>();
        for (int c : clock24) {
            out.add(Math.floorMod(c - 1, 24));
            out.add(c);
        }
        return Optional.of(new Hit.Hours(out));
    }

    private record Rule(Pattern pattern, BiFunction<MatchResult, LocalDate, Optional<Hit>> handler) {
    }

    private sealed interface Hit {

        record Days(LocalDate from, LocalDate toExclusive) implements Hit {
        }

        record Recent(Duration window) implements Hit {
        }

        record Hours(Set<Integer> values) implements Hit {
        }
    }
}
