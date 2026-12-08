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
 *   <li><b>V5</b> text 는 TextNormalizer 정규화 + 앞뒤 공백 제거로 <b>정규화</b>, {@value #MAX_TEXT} code point 초과는 거부.</li>
 *   <li><b>V7</b>(검색 조건 필터 12-08) 종류·주체·위치 조건은 닫힌 어휘({@link SearchVocabulary}) 안의 값만 남기고 <b>버린다</b>(거부가
 *       아니다 — 조건 하나가 틀렸다고 날짜·사람 해석까지 버리지 않는다). 위치는 가구 id 와 관계(ON·IN_FRONT·무관)가 모두 목록 안이어야
 *       남는다. 무엇을 버렸는지는 개수만 돌려준다({@link Result#dropped()}).</li>
 *   <li><b>V8</b>(검토 S2·S3) 규칙 해석({@link ConditionWords})과 같은 규칙으로 <b>정규화</b>: 질의에 선택 표현(-거나·또는 …)이 없는데
 *       종류가 여럿이면 우선순위(FALL &gt; LOITERING &gt; TRANSIT &gt; UNKNOWN_DETECTED)의 하나만 남긴다 — match any 로 넓어지지 않게.
 *       종류·주체·위치 조건이 있는데 남은 문장이 기능어뿐("누가", "두")이면 빈 문장(필터만 질의). LLM 이 지침을 어겨도 같은 결과다.</li>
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
     * @param normalized 정규화를 적용한 결과(위반이 있어도 채운다 — 호출자가 버린다)
     * @param violations 거부 사유(규칙 id), 비면 통과
     * @param dropped    V7 로 버린 조건 값 수(로그용 — 값은 싣지 않는다)
     */
    public record Result(ParsedQuery normalized, List<Rule> violations, int dropped) {

        public Result(ParsedQuery normalized, List<Rule> violations) {
            this(normalized, violations, 0);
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
        if (text.codePointCount(0, text.length()) > MAX_TEXT) {
            violations.add(Rule.V5_TEXT);
        }

        List<String> types = p.types().stream().filter(t -> SearchVocabulary.EventKind.of(t).isPresent()).toList();
        List<String> subjects = p.subjects().stream().filter(s -> SearchVocabulary.Subject.of(s).isPresent()).toList();
        List<ParsedQuery.Place> places = p.places().stream()
                .filter(pl -> SearchVocabulary.furniture(pl.classId()).isPresent()
                        && (pl.relation() == null || SearchVocabulary.Relation.of(pl.relation()).isPresent()))
                .toList();
        int dropped = p.types().size() - types.size() + p.subjects().size() - subjects.size()
                + p.places().size() - places.size();
        // V8: 규칙 해석과 같은 종류·문장 규칙 — 선택 표현 없이 종류가 여럿이면 우선순위의 하나, 조건이 걸렸는데 남은 문장이 기능어뿐이면 빈 문장
        if (types.stream().distinct().count() > 1 && !ConditionWords.offersAlternatives(ctx.query())) {
            types = List.of(ConditionWords.first(types.stream().map(t -> SearchVocabulary.EventKind.of(t).orElseThrow())
                    .toList()).name());
        }
        if ((!types.isEmpty() || !subjects.isEmpty() || !places.isEmpty()) && ConditionWords.onlyFiller(text)) {
            text = "";
        }

        ParsedQuery normalized = new ParsedQuery(p.from(), p.to(), hours, text, p.people(), p.peopleMode(), types, subjects,
                places);
        if (interpretation.source() != Interpretation.Source.RULE && normalized.filterOnly()
                && !normalized.hasTimeCondition() && !normalized.hasPeople() && !normalized.hasEventConditions()
                && ctx.query().codePoints().anyMatch(Character::isLetterOrDigit)) {
            violations.add(Rule.V6_EMPTY);
        }
        return new Result(normalized, List.copyOf(violations), dropped);
    }

    private static boolean withinBounds(Instant reference, Instant from, Instant to) {
        return Duration.between(from, to).compareTo(Duration.ofDays(MAX_SPAN_DAYS)) <= 0
                && !from.isBefore(reference.minus(Duration.ofDays(MAX_SPAN_DAYS)))
                && !to.isAfter(reference.plus(Duration.ofDays(MAX_FUTURE_DAYS)));
    }
}
