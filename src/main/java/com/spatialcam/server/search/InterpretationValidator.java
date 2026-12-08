package com.spatialcam.server.search;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.SortedSet;

import com.spatialcam.server.common.TextNormalizer;

/**
 * 질의 해석 결과의 공통 불변식 — 어느 {@link QueryInterpreter} 구현이든 같은 검사를 받는다(질의 해석 계획 2절). 위반은 규칙 id 만
 * 돌려준다(값·원문 없음 — 12절). 같은 뜻의 다른 표기는 고쳐 쓰고(정규화), 뜻이 틀릴 수 있는 것만 거부한다.
 *
 * <ul>
 *   <li><b>V1</b> from·to 는 함께(ParsedQuery 생성자) 그리고 from &lt; to.</li>
 *   <li><b>V2</b> 범위 상한: 길이 ≤ {@value #MAX_SPAN_DAYS}일, from ≥ 기준 − {@value #MAX_SPAN_DAYS}일, to ≤ 기준 +
 *       {@value #MAX_FUTURE_DAYS}일. 미래 쪽 여유는 규칙 파서의 실제 범위에서 정했다: "이번 달" 의 끝(다음 달 1일)이 최대 31일 뒤,
 *       "이번 주말"·"이번 X요일" 이 최대 7일 뒤, "오늘 밤 1시" 가 다음날 02시 — 계약 테스트가 확인한다.</li>
 *   <li><b>V3</b> 시간대: null 이거나 0–23 의 비지 않은 부분집합. 24개 전부면 "조건 없음" 으로 <b>정규화</b>(null), 범위 밖·빈 집합은 거부.</li>
 *   <li><b>V4</b> people ⊂ 등록 이름(nameKey 비교 — 검색의 사람 필터와 같은 규칙), 중복 없음. 지어낸 이름은 사람 필터를 엉뚱하게 거므로
 *       거부.</li>
 *   <li><b>V5</b> text 는 TextNormalizer 정규화 + 앞뒤 공백 제거로 <b>정규화</b>, {@value #MAX_TEXT} code point 초과는 거부(V8 로
 *       고친 뒤의 text 로 잰다).</li>
 *   <li><b>V7</b>(검색 조건 필터 12-08) 종류·주체·위치 조건은 닫힌 어휘({@link SearchVocabulary}) 안의 값만 남기고 <b>버린다</b>(거부가
 *       아니다 — 조건 하나가 틀렸다고 날짜·사람 해석까지 버리지 않는다). 위치는 가구 id 와 관계(ON·IN_FRONT·무관)가 모두 목록 안이어야
 *       남는다. 무엇을 버렸는지는 개수만 돌려준다({@link Result#dropped()}).</li>
 *   <li><b>V8</b>(검토 S2·S3, 재검토 S1·N1) 규칙 해석({@link ConditionWords})과 같은 함수·같은 순서로 <b>정규화</b>:
 *       <ol>
 *         <li>원 질의가 종류를 선택지로 내지 않는데({@link ConditionWords#offersAlternatives} — 종류 낱말에 붙은 -거나, 두 종류 낱말
 *             사이의 또는·아니면) 종류가 여럿이면 우선순위(FALL &gt; LOITERING &gt; TRANSIT &gt; UNKNOWN_DETECTED)의 하나만 남기고,
 *             원 질의에서 버린 종류로 읽힌 낱말({@link ConditionWords#kindWordsBesides})을 text 에 없으면 질의 순서대로 붙인다 —
 *             match any 로 넓어지지 않고, 조건으로 표현되지 않은 말은 의미 문장에 남는다("들어와서 넘어진" → FALL + "들어와서").</li>
 *         <li>종류·주체·위치 조건이 있으면 잡음 낱말(누가·영상 …)과 수식 없는 "사람" 을 빼고({@link ConditionWords#withoutFiller}),
 *             남은 것이 기능어뿐("두", "몇 명이")이면 빈 문장(필터만 질의).</li>
 *       </ol>
 *       그래서 LLM 이 지침을 어겨 [TRANSIT, FALL] + "" 또는 "누가" 를 내도 규칙 해석과 같은 결과다(종류·text 에 대해 — 시간·사람은
 *       LLM 것 그대로). 한계: LLM 이 종류 하나만 내고 다른 종류 낱말을 text 에서 지운 경우는 되살리지 않는다(종류를 줄이지 않았으니
 *       고칠 근거가 없다). 무엇을 고쳤는지는 개수만 돌려준다({@link Result#normalization()}).</li>
 *   <li><b>V6</b> 조건이 하나도 없는 빈 결과(필터만 ∧ 시간 조건 없음 ∧ 사람 없음 ∧ 종류·주체·위치 없음)인데 원 질의에 글자·숫자가 있으면 거부 — 해석기가 질의를
 *       다 지워 버린 경우. 규칙 결과에는 적용하지 않는다(규칙은 "?" 같은 질의에서만 그렇게 되고, 그건 이미 "결과 없음" 으로 처리한다).</li>
 * </ul>
 */
public final class InterpretationValidator {

    static final long MAX_SPAN_DAYS = 3651;
    static final long MAX_FUTURE_DAYS = 32;
    static final int MAX_TEXT = 200;

    public enum Rule { V1_RANGE_ORDER, V2_RANGE_BOUNDS, V3_HOURS, V4_PEOPLE, V5_TEXT, V6_EMPTY }

    /**
     * V8 이 고친 것의 개수(재검토 N2) — LLM 이 지침을 어긴 정도를 로그로 세는 데 쓴다. 개수만, 낱말·원문은 싣지 않는다.
     *
     * @param kinds    선택 표현이 없어 버린 종류 수
     * @param restored 버린 종류의 낱말 중 text 에 되살린 수
     * @param filler   text 에서 뺀 잡음 낱말·수식 없는 "사람" 수
     * @param cleared  남은 text 가 기능어뿐이라 비웠으면 1
     */
    public record Normalization(int kinds, int restored, int filler, int cleared) {

        public static final Normalization NONE = new Normalization(0, 0, 0, 0);

        public int total() {
            return kinds + restored + filler + cleared;
        }
    }

    /**
     * @param normalized    정규화를 적용한 결과(위반이 있어도 채운다 — 호출자가 버린다)
     * @param violations    거부 사유(규칙 id), 비면 통과
     * @param dropped       V7 로 버린 조건 값 수(로그용 — 값은 싣지 않는다)
     * @param normalization V8 이 고친 것의 개수(로그용)
     */
    public record Result(ParsedQuery normalized, List<Rule> violations, int dropped, Normalization normalization) {

        public Result(ParsedQuery normalized, List<Rule> violations) {
            this(normalized, violations, 0, Normalization.NONE);
        }

        public boolean valid() {
            return violations.isEmpty();
        }
    }

    public Result validate(QueryContext ctx, Interpretation interpretation) {
        ParsedQuery p = interpretation.parsed();
        List<Rule> violations = new ArrayList<>();

        if (p.from() != null && !p.from().isBefore(p.to())) {
            violations.add(Rule.V1_RANGE_ORDER);
        }
        if (p.from() != null && !withinBounds(ctx.reference(), p.from(), p.to())) {
            violations.add(Rule.V2_RANGE_BOUNDS);
        }

        SortedSet<Integer> hours = p.hoursKst();
        if (hours != null) {
            if (hours.isEmpty() || hours.first() < 0 || hours.last() > 23) {
                violations.add(Rule.V3_HOURS);
            } else if (hours.size() == 24) {
                hours = null;   // 하루 전체 = 조건 없음
            }
        }

        Set<String> registered = new HashSet<>();
        ctx.names().forEach(n -> registered.add(TextNormalizer.nameKey(n)));
        Set<String> seen = new HashSet<>();
        for (String person : p.people()) {
            String key = person == null ? "" : TextNormalizer.nameKey(person);
            if (key.isEmpty() || !registered.contains(key) || !seen.add(key)) {
                violations.add(Rule.V4_PEOPLE);
                break;
            }
        }

        String text = TextNormalizer.normalize(p.text()).strip();

        List<String> types = p.types().stream().filter(t -> SearchVocabulary.EventKind.of(t).isPresent()).toList();
        List<String> subjects = p.subjects().stream().filter(s -> SearchVocabulary.Subject.of(s).isPresent()).toList();
        List<ParsedQuery.Place> places = p.places().stream()
                .filter(pl -> SearchVocabulary.furniture(pl.classId()).isPresent()
                        && (pl.relation() == null || SearchVocabulary.Relation.of(pl.relation()).isPresent()))
                .toList();
        int dropped = p.types().size() - types.size() + p.subjects().size() - subjects.size()
                + p.places().size() - places.size();
        // V8: 규칙 해석과 같은 종류·문장 규칙(순서도 규칙 경로와 같다)
        int kindsNarrowed = 0;
        int restored = 0;
        int filler = 0;
        int cleared = 0;
        long distinctKinds = types.stream().distinct().count();
        if (distinctKinds > 1 && !ConditionWords.offersAlternatives(ctx.query())) {
            SearchVocabulary.EventKind keep = ConditionWords.first(types.stream()
                    .map(t -> SearchVocabulary.EventKind.of(t).orElseThrow()).toList());
            types = List.of(keep.name());
            kindsNarrowed = (int) distinctKinds - 1;
            List<String> back = new ArrayList<>(List.of(text.isEmpty() ? new String[0] : text.split("\\s+")));
            for (String word : ConditionWords.kindWordsBesides(ctx.query(), keep)) {
                if (!text.contains(word)) {   // LLM 이 이미 text 에 둔 낱말은 겹치지 않게
                    back.add(word);
                    restored++;
                }
            }
            text = String.join(" ", back);
        }
        if (!types.isEmpty() || !subjects.isEmpty() || !places.isEmpty()) {
            String stripped = ConditionWords.withoutFiller(text);
            filler = words(text) - words(stripped);
            text = stripped;
            if (ConditionWords.onlyFiller(text)) {
                cleared = text.isEmpty() ? 0 : 1;
                text = "";
            }
        }
        if (text.codePointCount(0, text.length()) > MAX_TEXT) {
            violations.add(Rule.V5_TEXT);
        }

        ParsedQuery normalized = new ParsedQuery(p.from(), p.to(), hours, text, p.people(), p.peopleMode(), types, subjects,
                places);
        if (interpretation.source() != Interpretation.Source.RULE && normalized.filterOnly()
                && !normalized.hasTimeCondition() && !normalized.hasPeople() && !normalized.hasEventConditions()
                && ctx.query().codePoints().anyMatch(Character::isLetterOrDigit)) {
            violations.add(Rule.V6_EMPTY);
        }
        return new Result(normalized, List.copyOf(violations), dropped,
                new Normalization(kindsNarrowed, restored, filler, cleared));
    }

    private static int words(String text) {
        return text.isBlank() ? 0 : text.strip().split("\\s+").length;
    }

    private static boolean withinBounds(Instant reference, Instant from, Instant to) {
        return Duration.between(from, to).compareTo(Duration.ofDays(MAX_SPAN_DAYS)) <= 0
                && !from.isBefore(reference.minus(Duration.ofDays(MAX_SPAN_DAYS)))
                && !to.isAfter(reference.plus(Duration.ofDays(MAX_FUTURE_DAYS)));
    }
}
