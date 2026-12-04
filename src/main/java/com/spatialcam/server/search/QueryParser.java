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
 *   <li><b>정규화</b>: NFC, 전각 ASCII(U+FF01–FF5E, "３시"·"１１／３")를 반각으로, 모든 공백 문자(\p{Z}: NBSP·전각 공백 등)를
 *       보통 공백으로. 이름 비교는 같은 정규화 + 영문 대소문자 무시. NFKC 는 쓰지 않는다 — 호환 자모를 조합형으로 바꿔("ㅋㅋ", "ㄱㅏ방"→"가방") 문장과 앞말 검사를 망가뜨린다.
 *       한글·자모는 그대로 둔다.</li>
 *   <li><b>접속어</b>: 지운 시간 표현에 바로 붙은 접속 조사("어제랑", "아침이나")만 같이 지운다 — 따로 떨어진 낱말은 이름일 수
 *       있다("이나").</li>
 *   <li><b>해석 못 하는 표현은 오류로 만들지 않는다</b>: 날짜로 성립하지 않는 것(2월 30일, 13/1, 25시)은 시간 조건이 아니라
 *       문장의 일부로 남는다 — 의미 검색에는 잡음 수준이고, 400 으로 거절하면 사용자가 무엇이 틀렸는지 알기 어렵다.
 *       해석한 결과는 응답의 interpreted 로 보여 주므로 사용자가 바로 확인한다(8.1).</li>
 *   <li><b>날짜 × 시각</b>: 날짜가 하루짜리이고 시간 표현이 시각 하나("어제 밤 1시")면 시 목록 대신 그 시각 ±1시간의 창으로
 *       기간을 직접 좁힌다 — 자정을 넘는 창(어제 밤 12시 = 어제 23:00 ~ 오늘 01:00, 어제 밤 1시 = 오늘 00:00 ~ 02:00)은 날짜 ∧ 시
 *       목록으로 표현할 수 없기 때문. "어제 한밤중" 도 밤의 연장으로 보고 다음날 0–3시 창. 그 밖(여러 날, 시간대 단어,
 *       오전·오후를 정할 수 없는 시각)은 날짜 ∧ 시 목록(곱)이다.</li>
 *   <li>날짜 표현이 여럿이면 모두 덮는 범위(최소 시작 ~ 최대 끝 — "월요일이나 수요일" 은 화요일도 포함하는 한계), 시간 표현이
 *       여럿이면 합집합. 합집합이 하루 전체(0–23시)면 시간 조건이 없는 것으로 본다.</li>
 *   <li>정규식은 모두 길이가 정해진 반복만 쓴다(중첩 수량자 없음) — 긴 입력에서도 선형. 길이 상한(200자)은 컨트롤러가 건다.</li>
 *   <li><b>사람 이름(6-3 A)</b>: 호출하는 쪽이 등록 이름 목록을 넘긴다(순수 함수 유지 — 이름은 사용자 데이터라 요청마다 읽는다).
 *       시간 표현을 먼저 잡은 뒤, 남은 글자에서 <b>긴 이름부터</b> 찾는다(잡힌 글자는 다시 쓰지 않음 — "엄마" 와 "엄마친구"면
 *       "엄마친구" 가 먼저). 다른 낱말의 일부는 이름이 아니다: 앞 글자가 한글·영문이면 건너뛰고, 뒤에는 낱말 끝 또는 붙은 조사
 *       ("엄마가", "아빠랑", "민수한테")만 올 수 있다 — 조사도 같이 지운다(남은 문장이 "가 넘어짐" 처럼 의미 검색을 흐리지 않게).
 *       찾은 이름은 남은 문장에서 빠진다 → 이름만 남은 질의("어제 엄마")는 필터만 질의가 된다.</li>
 *   <li><b>함께(사용자 결정 12-04)</b>: 이름이 2개 이상이고 남은 문장에 떨어진 낱말 "함께·같이·둘이"(+ "서·한·있는" 같은 짧은 꼬리,
 *       "다같이·둘이서")가 있으면 {@link ParsedQuery.PeopleMode#ALL} — 한 이벤트에 모두 있어야 한다. 그 낱말은 문장에서 뺀다(의미
 *       검색이 아니라 조건이므로). 없으면 지금처럼 누구라도(ANY). 이름이 하나면 그 낱말은 문장에 남긴다("엄마 누구랑 같이").</li>
 *   <li>로그를 쓰지 않는다 — 검색어는 사생활 정보다(12절).</li>
 *   <li>지원하지 않음(한계): 시각 범위("7시부터 9시까지"의 두 번째 시각은 따로 해석), "7시반"·"3시 30분", "다음 주".
 *       "오늘 밤 1시" 는 항상 다음날 00–02시(밤 규칙). 여러 날 + 시각은 각 날 0시 기준 시 목록이라 자정을 넘는 시각(밤 1시 등)은
 *       하루씩 밀린다(창은 하루짜리 날짜에만).</li>
 * </ul>
 *
 * 규칙은 위에서부터 적용하고, 이미 다른 규칙이 차지한 글자는 다시 쓰지 않는다 → 긴 표현이 먼저("지난주 월요일" 이 "지난주"
 * 보다, "한밤중" 이 "밤" 보다, "오전 7시" 가 "오전" 보다).
 */
@Component
public class QueryParser {

    static final ZoneId KST = ZoneId.of("Asia/Seoul");

    /** 시간 표현 뒤에 붙는 말 — 함께 지운다("어제에", "3시쯤에", "저녁부터", "오늘은", "저녁엔"). 긴 것부터. */
    private static final String TAIL = "(?:쯤|경)?(?:에는|에도|에|엔|부터|까지|동안|께|은|는|도|의)?";
    private static final String DOW = "([월화수목금토일])요일";
    private static final String THIS_WEEK = "이번\\s?주(?!말)";
    private static final String LAST_WEEK = "(?:지난|저번)\\s?주(?!말)";
    /** 아침밥·점심식사 등은 식사 이야기 — 시간대로 잡지 않고 문장에 남긴다. */
    private static final String NOT_A_MEAL = "(?!밥|식사)";

    /**
     * 시간 표현 바로 뒤에 붙은 접속 조사("어제랑", "아침이나 저녁") — 그 뒤가 낱말 끝일 때만. 긴 것부터. 이름·낱말일 수 있는 것
     * ("이나", "나", "하고" …)이라 떨어져 있으면 지우지 않는다.
     */
    private static final Pattern GLUED_CONNECTIVE = Pattern.compile("(?:이랑|랑|하고|이나|나|와|과)(?![\\p{L}\\p{N}])");

    /** 이름·내용어가 될 수 없는 접속어 — 떨어진 낱말이어도 남은 문장에서 지운다("어제 그리고 오늘" → 필터만). */
    private static final Set<String> STANDALONE_CONNECTIVES = Set.of("그리고", "또는", "및", "아니면", "혹은");

    /** 여러 이름을 "한 이벤트에 모두" 로 묶는 떨어진 낱말(클래스 설명 — 함께). 낱말 전체가 맞아야 한다("같이하다" 아님). */
    private static final Pattern TOGETHER = Pattern.compile(
            "(?:함께|같이|다같이|둘이|둘이서)(?:서|한|하는|했던|있는|있던|있었던|있을|있다|있었다|나온|나왔던)?");

    /** 함께 낱말 바로 뒤에 띄어 쓴 "있는·있던·나온" 등 — 함께 낱말과 같이 뺀다. */
    private static final Pattern TOGETHER_TAIL = Pattern.compile("있는|있던|있었던|있을|있다|있었다|나온|나왔던");

    /** 이름 뒤에 붙는 조사 하나(긴 것부터). */
    private static final String PARTICLE = "에게서|한테서|이랑|하고|에게|한테|께서|까지|부터|으로|처럼|보다|이가|이는|이도|이를|이의|이와|이나|랑|가|는|은|을|를|와|과|의|도|만|께|로|나|이";

    /**
     * 이름 바로 뒤에 붙을 수 있는 조사(없음·하나·둘 연쇄 — "엄마한테도", "아빠까지는") + 낱말 끝. 정규식이 짧은 후보에서 낱말 끝을 못
     * 찾으면 다음 후보로 되돌아간다. 조사가 아닌 글자가 이어지면(다른 낱말의 일부) 이름으로 보지 않는다.
     * <p>한계: 세 개 이상 연쇄, 서술격("엄마였다"), 호격("엄마야")은 조사로 보지 않는다 — 그 질의는 이름이 잡히지 않고 의미 검색만
     * 한다(사람 필터 없음, interpreted.people 로 사용자가 확인). 반대로 이름이 보통 낱말과 같으면("유리" 라는 사람 + "유리로 된 컵")
     * 그 낱말이 이름으로 잡혀 사람 필터가 걸린다 — 규칙 파서의 한계(N-1), interpreted.people 로 드러난다.
     */
    private static final Pattern NAME_TAIL = Pattern.compile(
            "(?:(?:" + PARTICLE + ")(?:" + PARTICLE + ")?)?(?![\\p{L}\\p{N}])");

    /** 2월 29일을 찾으러 거슬러 올라갈 최대 해 — 직전 윤년은 최대 8년 전(1900·2100 같은 해 포함). */
    private static final int LEAP_SEARCH_YEARS = 8;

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
        // 주말 = 토·일. 이번 주말 = 이번 주의 토·일, 지난 주말 = 지난주의 토·일, 그냥 주말 = 오늘 포함 가장 최근의 토·일
        rule("(지난|저번|이번)\\s?주말", (m, today) -> weekend(monday(today).minusWeeks(m.group(1).equals("이번") ? 0 : 1)));
        rule("주말", (m, today) -> weekend(monday(today.with(TemporalAdjusters.previousOrSame(DayOfWeek.SATURDAY)))));
        rule("(?<!\\d)(\\d{1,2})\\s?월\\s?(\\d{1,2})\\s?일", (m, today) -> monthDay(m.group(1), m.group(2), today));
        rule("(?<![\\d/])(\\d{1,2})/(\\d{1,2})(?![\\d/])", (m, today) -> monthDay(m.group(1), m.group(2), today));
        rule("(?<!\\d)(\\d{1,3})\\s?일\\s?전", (m, today) -> daysAgo(Integer.parseInt(m.group(1)), today));
        rule("(하루|이틀|사흘|나흘)\\s?전", (m, today) -> daysAgo(switch (m.group(1)) {
            case "하루" -> 1;
            case "이틀" -> 2;
            case "사흘" -> 3;
            default -> 4;
        }, today));
        // 엊그제·엊그저께 = "어제와 그제" — 이틀 범위(그제 00:00 ~ 오늘 00:00)
        rule("엊그저께|엊그제", (m, today) -> days(today.minusDays(2), today));
        rule("그저께|그제(?!서?야)", (m, today) -> day(today.minusDays(2)));
        // 어젯밤·간밤·지난밤 = 어제 + 밤: 날짜만 여기서 잡고, 뒤의 "밤"(또는 "밤 1시")은 시간 규칙이 잡는다(앞말이 잡혀 있어 붙여 써도 된다)
        rule("어젯(?=\\s?밤(?![색나송톨]))|간(?=밤(?![색나송톨]))|지난(?=\\s?밤(?![색나송톨]))",
                (m, today) -> day(today.minusDays(1)));
        rule("어제", (m, today) -> day(today.minusDays(1)));
        rule("오늘", (m, today) -> day(today));
        rule(THIS_WEEK, (m, today) -> days(monday(today), monday(today).plusWeeks(1)));
        rule(LAST_WEEK, (m, today) -> days(monday(today).minusWeeks(1), monday(today)));
        rule("이번\\s?달", (m, today) -> days(today.withDayOfMonth(1), today.withDayOfMonth(1).plusMonths(1)));
        rule("(?:지난|저번)\\s?달", (m, today) -> days(today.withDayOfMonth(1).minusMonths(1), today.withDayOfMonth(1)));
        rule("최근|요즘", (m, today) -> Optional.of(new Hit.Recent()));
        rule(DOW, (m, today) -> day(today.with(TemporalAdjusters.previousOrSame(dow(m.group(1))))));
        // ---- 시각 — 시간대 단어가 앞에 붙은 것부터. "3시간" 은 길이라 제외
        rule("(오전|오후|새벽|아침|점심|저녁|한밤중|밤)\\s?(\\d{1,2})\\s?시(?!간)", (m, today) ->
                clockOf(m.group(1), Integer.parseInt(m.group(2))));
        rule("(?<!\\d)(\\d{1,2})\\s?시(?!간)", (m, today) -> clockOf(null, Integer.parseInt(m.group(1))));
        rule("자정", (m, today) -> clock(24));   // = 밤 12시 (그날이 끝나는 0시)
        // ---- 시간대
        rule("한밤중", (m, today) -> Optional.of(new Hit.Hours(range(0, 3), 24, 27)));   // 날짜와 함께면 다음날 0–3시
        rule("새벽", (m, today) -> hours(period("새벽")));
        rule("아침" + NOT_A_MEAL, (m, today) -> hours(period("아침")));
        rule("오전", (m, today) -> hours(period("오전")));
        rule("점심" + NOT_A_MEAL, (m, today) -> hours(period("점심")));
        rule("오후", (m, today) -> hours(period("오후")));
        rule("저녁" + NOT_A_MEAL, (m, today) -> hours(period("저녁")));
        rule("밤(?![색나송톨])", (m, today) -> hours(period("밤")));   // 밤색·밤나무·밤송이·밤톨은 시간이 아니다
    }

    /** 운영 경로: 주입된 시계(현재 시각) 기준. */
    public ParsedQuery parse(String query) {
        return parse(query, clock.instant());
    }

    /**
     * @param reference 상대 표현("어제", "최근")의 기준 시각 — 운영은 현재, 평가는 질의마다 고정한 referenceTime
     */
    public ParsedQuery parse(String query, Instant reference) {
        return parse(query, reference, List.of());
    }

    /** 운영 경로 + 사람 이름. */
    public ParsedQuery parse(String query, java.util.Collection<String> names) {
        return parse(query, clock.instant(), names);
    }

    /**
     * @param names 등록 이름들(이 사용자의 카메라 프로필 — 삭제 제외). 찾은 이름은 {@link ParsedQuery#people()} 로, 남은 문장에서는 뺀다
     */
    public ParsedQuery parse(String query, Instant reference, java.util.Collection<String> names) {
        String q = normalize(query);
        LocalDate today = reference.atZone(KST).toLocalDate();
        boolean[] taken = new boolean[q.length()];
        LocalDate dayFrom = null;
        LocalDate dayTo = null;
        boolean recent = false;
        List<Hit> times = new ArrayList<>();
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
                int end = m.end();
                Matcher glued = GLUED_CONNECTIVE.matcher(q).region(end, q.length());
                if (glued.lookingAt()) {
                    end = glued.end();   // "어제랑" 의 "랑" — 시간 표현에 붙은 접속 조사는 같이 지운다
                }
                for (int i = m.start(); i < end; i++) {
                    taken[i] = true;
                }
                Hit h = hit.get();
                if (h instanceof Hit.Days d) {
                    dayFrom = dayFrom == null || d.from().isBefore(dayFrom) ? d.from() : dayFrom;
                    dayTo = dayTo == null || d.toExclusive().isAfter(dayTo) ? d.toExclusive() : dayTo;
                } else if (h instanceof Hit.Recent) {
                    recent = true;
                } else {
                    times.add(h);
                }
            }
        }

        Instant from = dayFrom == null ? null : dayFrom.atStartOfDay(KST).toInstant();
        Instant to = dayTo == null ? null : dayTo.atStartOfDay(KST).toInstant();
        if (recent) {
            Instant f = reference.minus(Duration.ofDays(7));
            from = from == null || f.isBefore(from) ? f : from;
            to = to == null || reference.isAfter(to) ? reference : to;
        }
        Set<Integer> hours = null;
        boolean singleDay = !recent && dayFrom != null && dayTo.equals(dayFrom.plusDays(1));
        int[] window = times.size() == 1 ? times.get(0).window() : null;
        if (singleDay && window != null) {
            // 하루 ∧ 시각 하나 → 창으로 좁힌다 (자정을 넘을 수 있다)
            from = dayFrom.atStartOfDay(KST).plusHours(window[0]).toInstant();
            to = dayFrom.atStartOfDay(KST).plusHours(window[1]).toInstant();
        } else if (!times.isEmpty()) {
            hours = new TreeSet<>();
            for (Hit t : times) {
                hours.addAll(t.hourList());
            }
            if (hours.size() == 24) {
                hours = null;   // 하루 전체 = 조건 없음 ("오전이나 오후")
            }
        }
        List<String> people = people(q, taken, names);
        String text = rest(q, taken);
        ParsedQuery.PeopleMode mode = ParsedQuery.PeopleMode.ANY;
        if (people.size() >= 2) {
            List<String> words = text.isEmpty() ? List.of() : List.of(text.split(" "));
            List<String> kept = new ArrayList<>();
            for (int i = 0; i < words.size(); i++) {
                if (!TOGETHER.matcher(words.get(i)).matches()) {
                    kept.add(words.get(i));
                } else if (i + 1 < words.size() && TOGETHER_TAIL.matcher(words.get(i + 1)).matches()) {
                    i++;   // 띄어 쓴 "같이 있는" 의 "있는" 도 조건의 일부
                }
            }
            if (kept.size() < words.size()) {
                mode = ParsedQuery.PeopleMode.ALL;
                text = String.join(" ", kept);
            }
        }
        return new ParsedQuery(from, to, hours == null ? null : new TreeSet<>(hours), text, people, mode);
    }

    /**
     * 문장에 이 이름이 사람 이름으로 나오는지 — 검색의 이름 규칙 그대로(같은 정규화, 영문 대소문자 무시, 앞 글자 낱말 경계, 붙은 조사
     * 0–2개)이되 시간 표현을 먼저 지우지 않는다. 검색어가 아니라 사람이 쓴 설명 문장을 볼 때 쓴다(프로필 삭제 시 직접 고친 설명
     * 정리 중 1자 이름의 판정 — {@code EventTagService#namesForErasure}, 2자 이상은 더 느슨한 부분 문자열). 한계도 같다: 별명·오타·띄어쓰기 변형은 못 찾고, 보통 낱말과 같은
     * 이름은 그 낱말도 이름으로 본다(N-1).
     */
    public static boolean mentions(String text, String name) {
        if (text == null || name == null) {
            return false;
        }
        String q = normalize(text);
        return !people(q, new boolean[q.length()], List.of(name)).isEmpty();
    }

    /** 등록 이름 찾기(클래스 설명의 규칙). 찾은 글자(+ 붙은 조사)를 taken 으로 표시하고, 질의에 나온 순서대로 이름을 돌려준다. */
    private static List<String> people(String q, boolean[] taken, java.util.Collection<String> names) {
        if (names == null || names.isEmpty()) {
            return List.of();
        }
        List<String> byLength = names.stream()
                .filter(n -> n != null && !normalize(n).strip().isEmpty())   // \\p{Z} 공백뿐인 이름도 빈 이름(M1)
                .distinct()
                .sorted(java.util.Comparator.comparingInt((String n) -> normalize(n).strip().length()).reversed()
                        .thenComparing(java.util.Comparator.naturalOrder()))
                .toList();
        java.util.TreeMap<Integer, String> found = new java.util.TreeMap<>();
        for (String name : byLength) {
            String n = normalize(name).strip();
            if (n.isEmpty()) {
                continue;   // 빈 needle 은 indexOf 가 끝에서 멈추지 않는다 — 위 필터와 함께 이중으로 막는다
            }
            for (int at = indexOfIgnoreCase(q, n, 0); at >= 0; at = indexOfIgnoreCase(q, n, at + 1)) {
                int end = at + n.length();
                if (anyTaken(taken, at, end) || gluedToAWord(q, taken, at)) {
                    continue;
                }
                Matcher tail = NAME_TAIL.matcher(q).region(end, q.length());
                if (!tail.lookingAt()) {
                    continue;   // 다른 낱말의 일부("민트" 속 "민")
                }
                for (int i = at; i < tail.end(); i++) {
                    taken[i] = true;
                }
                found.put(at, name);
            }
        }
        return found.values().stream().distinct().toList();
    }

    /** 대소문자 무시(영문 이름 — "Jisu" = "jisu") 부분 문자열 위치. 길이가 바뀌는 소문자화 대신 regionMatches 로 위치를 보존한다. */
    private static int indexOfIgnoreCase(String q, String needle, int from) {
        for (int i = Math.max(from, 0); i + needle.length() <= q.length(); i++) {
            if (q.regionMatches(true, i, needle, 0, needle.length())) {
                return i;
            }
        }
        return -1;
    }

    // ---------------------------------------------------------------- 정규화·나머지 문장

    /**
     * 전각 ASCII(U+FF01–FF5E)를 반각으로, Unicode 공백(\p{Z}: NBSP, 전각 공백 …)을 보통 공백으로. 한글·자모·그 밖의 문자는
     * 그대로(NFKC 를 쓰지 않는 이유는 클래스 설명). 검색 서비스도 빈 질의 판정에 같은 정규화를 쓴다.
     */
    static String normalize(String query) {
        return com.spatialcam.server.common.TextNormalizer.normalize(query);
    }

    /** 잡힌 글자를 빼고 공백 정리, 떨어진 기능어 접속어({@link #STANDALONE_CONNECTIVES}) 제거. */
    private static String rest(String q, boolean[] taken) {
        StringBuilder rest = new StringBuilder(q.length());
        for (int i = 0; i < q.length(); i++) {
            rest.append(taken[i] ? ' ' : q.charAt(i));
        }
        String text = rest.toString().replaceAll("\\s+", " ").strip();
        if (text.isEmpty()) {
            return text;
        }
        return java.util.Arrays.stream(text.split(" "))
                .filter(w -> !STANDALONE_CONNECTIVES.contains(w))
                .collect(Collectors.joining(" "));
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

    /** 그 주(월요일 시작)의 토·일. */
    private static Optional<Hit> weekend(LocalDate monday) {
        return days(monday.plusDays(5), monday.plusDays(7));
    }

    private static Optional<Hit> daysAgo(int n, LocalDate today) {
        return n < 1 || n > 3650 ? Optional.empty() : day(today.minusDays(n));
    }

    /**
     * M월 D일 · M/D: 오늘 이전(오늘 포함)의 가장 최근 그 날짜 — 올해가 미래면 작년. 2월 29일은 직전 윤년까지 거슬러 올라간다
     * (최대 {@value #LEAP_SEARCH_YEARS}년). 어느 해에도 없는 날짜(2월 30일, 13월)는 날짜가 아니다.
     */
    private static Optional<Hit> monthDay(String month, String dayOfMonth, LocalDate today) {
        int mo = Integer.parseInt(month);
        int d = Integer.parseInt(dayOfMonth);
        for (int back = 0; back <= LEAP_SEARCH_YEARS; back++) {
            try {
                LocalDate date = LocalDate.of(today.getYear() - back, mo, d);
                if (!date.isAfter(today)) {
                    return day(date);
                }
            } catch (DateTimeException notADateThatYear) {
                if (mo != 2 || d != 29) {
                    return Optional.empty();   // 해와 무관하게 없는 날짜
                }
            }
        }
        return Optional.empty();
    }

    private static Set<Integer> range(int startHour, int endHour) {
        return IntStream.range(startHour, endHour).boxed().collect(Collectors.toSet());
    }

    /** [startHour, endHour) 의 시 목록 — 날짜와 함께여도 목록(곱)으로 쓴다. */
    private static Optional<Hit> hours(int startHour, int endHour) {
        return Optional.of(new Hit.Hours(range(startHour, endHour), null, null));
    }

    private static Optional<Hit> hours(Period p) {
        return hours(p.startHour(), p.endHour());
    }

    /**
     * 시간대 단어의 시 범위 [startHour, endHour) — 규칙과 LLM 지침({@link ClaudeQueryInterpreter})이 같은 표를 쓴다(두 경로가 어긋나지
     * 않게, 사용자 결정 12-04). 한밤중(날짜와 함께면 다음날 0–3시)은 창이 따로 있어 여기 없다.
     */
    public record Period(String word, int startHour, int endHour) {
    }

    public static final List<Period> PERIODS = List.of(new Period("새벽", 0, 6), new Period("아침", 6, 10),
            new Period("오전", 0, 12), new Period("점심", 11, 14), new Period("오후", 12, 18), new Period("저녁", 18, 22),
            new Period("밤", 20, 24));

    static Period period(String word) {
        return PERIODS.stream().filter(p -> p.word().equals(word)).findFirst().orElseThrow();
    }

    /** 정해진 시각 하나. c 는 그날 0시 기준 시(24 이상 = 다음날 — 밤 12시는 24, 밤 1시는 25). */
    private static Optional<Hit> clock(int c) {
        return Optional.of(new Hit.Clock(List.of(c)));
    }

    /**
     * "N시(쯤)" = 그 시각 ±1시간. 앞의 시간대 단어로 오전/오후를 정한다. 시간대 단어와 맞지 않는 시각("오전 13시", "아침 12시")은
     * 시간대 단어를 버리고 시각만으로 해석한다(뒤의 숫자가 더 구체적이다). 단어가 없는 1–12시는 오전·오후 둘 다(읽는 법을
     * 확정할 수 없다 — 놓치는 것보다 넓게). 0–24 밖은 시각이 아니다.
     */
    private static Optional<Hit> clockOf(String period, int n) {
        if (n < 0 || n > 24) {
            return Optional.empty();
        }
        Integer c = period == null ? null : switch (period) {
            case "오전" -> n <= 12 ? n % 12 : null;                                // 오전 12시 = 0시
            case "오후" -> n >= 1 && n <= 12 ? n % 12 + 12 : (n >= 13 && n <= 23 ? n : null);
            case "새벽" -> n == 12 ? 0 : (n <= 7 ? n : null);
            case "아침" -> n >= 5 && n <= 11 ? n : null;
            case "점심" -> n == 11 || n == 12 ? n : (n == 1 || n == 2 ? n + 12 : null);
            case "저녁" -> n >= 5 && n <= 11 ? n + 12 : (n == 12 || n == 24 ? 24 : (n >= 17 && n <= 23 ? n : null));
            case "밤" -> n >= 6 && n <= 11 ? n + 12 : (n == 12 || n == 24 ? 24
                    : (n >= 1 && n <= 5 ? 24 + n : (n >= 18 && n <= 23 ? n : null)));   // 밤 1시 = 다음날 새벽 1시
            case "한밤중" -> n == 12 || n == 24 ? 24 : (n <= 4 ? 24 + n : null);
            default -> null;
        };
        if (c != null) {
            return clock(c);
        }
        // 시간대 단어가 없거나 맞지 않음 → 시각만
        if (n == 0 || n == 24 || n > 12) {
            return clock(n == 0 ? 0 : n);
        }
        return Optional.of(new Hit.Clock(List.of(n % 12, n % 12 + 12)));   // 오전·오후 둘 다
    }

    private record Rule(Pattern pattern, BiFunction<MatchResult, LocalDate, Optional<Hit>> handler) {
    }

    private sealed interface Hit {

        /** 시 목록(KST 0–23) — 날짜가 여러 날이거나 시각이 정해지지 않을 때. */
        default Set<Integer> hourList() {
            return Set.of();
        }

        /** 하루짜리 날짜와 함께일 때 쓸 [시작, 끝) 시(그날 0시 기준, 24 이상 = 다음날). 창으로 표현할 수 없으면 null. */
        default int[] window() {
            return null;
        }

        record Days(LocalDate from, LocalDate toExclusive) implements Hit {
        }

        /** 최근·요즘 = 기준 시각 전 7일. */
        record Recent() implements Hit {
        }

        /** 시간대 단어. 창이 있는 것은 한밤중(날짜와 함께면 다음날 0–3시)뿐. */
        record Hours(Set<Integer> values, Integer windowStart, Integer windowEnd) implements Hit {

            @Override
            public Set<Integer> hourList() {
                return values;
            }

            @Override
            public int[] window() {
                return windowStart == null ? null : new int[] {windowStart, windowEnd};
            }
        }

        /** 시각 후보들(그날 0시 기준 c). 후보가 하나일 때만 창 = [c−1, c+1). 시 목록 = 각 c 의 {c−1, c} mod 24. */
        record Clock(List<Integer> anchors) implements Hit {

            @Override
            public Set<Integer> hourList() {
                Set<Integer> out = new TreeSet<>();
                for (int c : anchors) {
                    out.add(Math.floorMod(c - 1, 24));
                    out.add(Math.floorMod(c, 24));
                }
                return out;
            }

            @Override
            public int[] window() {
                return anchors.size() == 1 ? new int[] {anchors.get(0) - 1, anchors.get(0) + 1} : null;
            }
        }
    }
}
