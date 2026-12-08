package com.spatialcam.server.search;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

import com.spatialcam.server.common.TextNormalizer;
import com.spatialcam.server.search.SearchVocabulary.EventKind;
import com.spatialcam.server.search.SearchVocabulary.Furniture;
import com.spatialcam.server.search.SearchVocabulary.Relation;
import com.spatialcam.server.search.SearchVocabulary.Subject;

/**
 * 규칙 해석의 종류·주체·위치 조건(검색 조건 필터 12-08) — LLM 해석이 실패하거나 꺼져 있을 때도 같은 조건이 걸리게, 작은 한국어 낱말
 * 사전으로 뽑는다. {@link QueryParser} 가 시간·이름을 뺀 <b>남은 문장</b>에 적용한다(QueryParser 는 시간·이름 엔진 그대로 둔다).
 * 순수 함수, 로그 없음(검색어는 사생활 정보).
 *
 * <ul>
 *   <li>낱말(띄어쓰기 단위)마다 본다. 종류: 넘어지·쓰러지·자빠지의 활용(-지/-져/-졌/-진/-짐/-질)·낙상 → FALL, 머무·머물·머문·체류·서성 /
 *       앉아·오래·가만히 + 있- → LOITERING, 지나가·나가·들어오·들어와·이동 → TRANSIT. 앞부분이 맞으면 낱말 전체를 조건으로 본다("넘어진",
 *       "머물던"). FALL 은 활용형만 — "12시 넘어서"·"문턱 넘어간"(넘다)·"쓰러뜨린"(남을)은 넘어짐이 아니다(검토 S1).</li>
 *   <li>종류가 둘 이상 잡히면 종류 낱말에 붙은 선택 표현(-거나·-든지, 두 종류 낱말 사이의 또는·혹은·아니면 —
 *       {@link #offersAlternatives})이 있을 때만 모두 남긴다. 시간·사람에 붙은 선택 표현("어제 또는 오늘")은 세지 않는다. 없으면
 *       {@link #PRIORITY}(FALL &gt; LOITERING &gt; TRANSIT) 의 첫 종류 하나만 조건으로 걸고, 버린 종류의 낱말은 조건으로 표현되지 않았으니
 *       의미 문장에 남긴다("들어와서 넘어진" → FALL + "들어와서", "오래 머물다 나간" → LOITERING + "나간"). 여러 종류를 match any 로
 *       넓히면 "머무는 영상에 넘어짐이 섞이던" 원래 문제가 돌아온다(검토 S2, 사용자 결정 a′).</li>
 *   <li>주체: 고양이·냥이·반려묘 → cat, 강아지·멍멍이·반려견·개 → dog(+ 붙은 조사). 수 표현 뒤의 "개"(두 개·스무 개·백 개·2~3 개)는
 *       단위라 건너뛴다(검토 N6). 사람(person)은 규칙으로 걸지 않는다 — 거의 모든 이벤트가 사람이라 조건이 결과를 좁히지 않고
 *       "모르는 사람이" 같은 수식을 해친다.</li>
 *   <li>위치: 가구 낱말 + (위·앞·근처·옆) + 조사. 관계는 위 = ON, 앞 = IN_FRONT, 그 밖(근처·옆·"소파에서")은 관계 무관(null).
 *       "소파 위에서" 처럼 띄어 쓴 관계 낱말도 같이 뺀다. "TV를"(목적어)·"침대보" 처럼 다른 조사·낱말이 붙으면 위치가 아니다.</li>
 *   <li>조건 낱말 바로 뒤의 "있는·있던" 은 조건의 일부로 같이 뺀다("소파 위에 있는", "넘어져 있던").</li>
 *   <li>낯선·모르는·처음 보는·미등록 + 사람 → UNKNOWN_DETECTED, <b>다른 종류 조건이 없고 그 말이 질의의 전부일 때만</b>(잡음 낱말 제외).
 *       "모르는 사람이 넘어진" 은 FALL 이고 "모르는 사람이" 는 문장에 남는다 — 감지 카드는 넘어짐의 속성이 아니다.</li>
 *   <li>조건이 하나라도 잡히면 잡음 낱말(영상·장면·모습·찾아줘 …, 의문사·전체 낱말 누가·어떤·무슨·혹시·다·모두·전부 …)과 수식 없는
 *       "사람" 을 문장에서 뺀다. 남은 것이 기능어뿐이면({@link #onlyFiller} — 잡음·수 관형사·1음절) 빈 문장, 즉 필터만 질의다("누가
 *       넘어진 영상" → "누가", "두 사람이 넘어진" → "두" 가 의미 문장이 되던 것, 검토 S3). 조건이 없으면 문장을 건드리지 않는다(이 기능
 *       이전과 같다).</li>
 * </ul>
 * 종류 우선순위·버린 종류 낱말의 복원·잡음 낱말 제거·기능어 판정은 검증기({@link InterpretationValidator} V8)도 LLM 결과에 같은
 * 함수로 적용한다 — 두 경로가 같은 규칙.
 * 한계: 부정("안 넘어진"), 길이 조건("10분 넘게"), 띄어쓰기가 크게 다른 표현은 모른다 — interpreted 로 사용자가 확인한다.
 */
public final class ConditionWords {

    private ConditionWords() {
    }

    /** 넘어지다·쓰러지다·자빠지다의 활용 앞부분(어간 + 지/져/졌/진/짐/질). "넘어서"·"넘어간"·"쓰러뜨린" 은 맞지 않는다. */
    private static final List<String> FALL = java.util.stream.Stream.concat(
            java.util.stream.Stream.of("넘어", "쓰러", "자빠").flatMap(stem -> java.util.stream.Stream.of("지", "져", "졌", "진",
                    "짐", "질").map(ending -> stem + ending)),
            java.util.stream.Stream.of("낙상")).toList();
    private static final List<String> LOITERING = List.of("머무", "머물", "머문", "머뭄", "체류", "서성", "앉아있", "오래있",
            "가만히있");
    private static final List<String> TRANSIT = List.of("지나가", "지나간", "지나갔", "지나감", "지나쳐", "지나다니", "나가", "나간",
            "나갔", "나감", "들어오", "들어온", "들어왔", "들어옴", "들어와", "들어가", "들어간", "들어갔", "이동");

    /** 선택 표현 없이 종류가 여럿이면 이 순서의 첫 종류만(검토 S2, 사용자 결정 a′). UNKNOWN_DETECTED 는 규칙에선 단독일 때만 나온다. */
    static final List<EventKind> PRIORITY = List.of(EventKind.FALL, EventKind.LOITERING, EventKind.TRANSIT,
            EventKind.UNKNOWN_DETECTED);
    private static final Set<String> OR_WORDS = Set.of("또는", "혹은", "아니면");
    private static final Pattern TRAILING_MARKS = Pattern.compile("[^\\p{L}\\p{N}]+$");

    /** "앉아 있는" 처럼 띄어 쓴 체류 표현의 앞 낱말 — 뒤가 있- 일 때만. */
    private static final Set<String> STAY_LEAD = Set.of("앉아", "오래", "가만히", "한참");
    /** 체류 낱말 앞의 길이 수식("오래 머문") — 조건의 일부. */
    private static final Set<String> STAY_ADVERB = Set.of("오래", "한참", "계속", "오랫동안", "가만히");

    private static final Pattern EXIST = Pattern.compile("있(?:는|던|었던|을|다|었다|음|어|고)?");
    private static final String PARTICLE = "(?:들)?(?:이랑|한테|에게|이가|가|이|를|을|는|은|도|랑|와|과|만|의)?";
    private static final Pattern CAT = Pattern.compile("(?:고양이|냥이|반려묘)" + PARTICLE);
    private static final Pattern DOG = Pattern.compile("(?:강아지|멍멍이|반려견|개)" + PARTICLE);
    /**
     * 수 표현 — 숫자(범위 "2~3" 포함)·고유어 수 관형사와 그 합성("열두", "두세", "서너", "스무")·큰 수(십·백·천·만)·몇·여러.
     * "개" 앞이면 단위(검토 N6), 조건을 뺀 뒤 혼자 남으면 기능어. "이 개"(지시어)는 넣지 않는다.
     */
    private static final Pattern COUNT_WORD = Pattern.compile("[0-9]+(?:[~\\-][0-9]+)?|(?:한|두|세|네|서|너|댓|다섯|여섯|일곱"
            + "|여덟|아홉|열|스무|스물|서른|마흔|쉰|예순|일흔|여든|아흔|몇|여러|수|십|백|천|만)+");
    /** 띄어 쓴 세는 말("두 명이", "세 마리") — 조건을 뺀 뒤 수 표현과 함께 남으면 기능어. */
    private static final Pattern COUNTER = Pattern.compile("(?:명|분|마리|번|개)(?:이|가|은|는|을|를|도|만|의)?");

    private static final String PLACE_PARTICLE = "(?:에서는|에서도|에서|에는|에도|에|의|으로|로|쪽|서)?";
    /** 가구 낱말 뒤에 붙을 수 있는 것 — 관계 낱말 + 조사. 그 밖이 붙으면 위치가 아니다. */
    private static final Pattern PLACE_TAIL = Pattern.compile("(위|앞|근처|옆|주변)?" + PLACE_PARTICLE);
    /** 띄어 쓴 관계 낱말. */
    private static final Pattern RELATION_WORD = Pattern.compile("(위|앞|근처|옆|주변)" + PLACE_PARTICLE);

    private static final Pattern PERSON_NOUN = Pattern.compile("사람(?:들)?(?:이|을|은|는|만|의|도|가|이랑|랑)?");
    private static final Set<String> UNKNOWN_LEAD = Set.of("낯선", "모르는", "미등록", "외부");
    private static final Pattern UNKNOWN_GLUED = Pattern.compile("(?:낯선|모르는)사람(?:들)?(?:이|을|은|는|만|의|도|가)?|외부인"
            + "(?:들)?(?:이|을|은|는|만|의|도|가)?");
    /** 조건이 걸린 질의에서 빼는 잡음 — 검색 요청 낱말, 의문사·전체 낱말(누가 넘어진 → 누가, 검토 S3), 선택 낱말(또는). */
    private static final Pattern NOISE = Pattern.compile(
            "(?:영상|장면|모습|화면|기록|순간|거|것|때|찾아줘|찾아|줘|보여줘|보여|찾기|검색|좀|누가|누구|누군가|어떤|무슨|혹시|다|모두"
                    + "|전부|아무|아무나|언제|어디|어디서|어디에서|또는|혹은|아니면)(?:들)?(?:을|를|이|가|은|는|만|도)?");

    /** 선택 표현을 남은 문장에서 찾는 {@link #apply(ParsedQuery, String)}(시험·남은 문장만 있을 때). */
    public static ParsedQuery apply(ParsedQuery p) {
        return apply(p, p.text());
    }

    /**
     * @param query 원 질의 — 선택 표현(-거나·또는 …)은 여기서 찾는다. 시간 파서가 "어제 또는 그제" 의 이음말로 "또는"·"아니면" 을
     *              남은 문장에서 빼므로, 검증기(V8)와 같이 원 질의를 본다
     * @return p 에 규칙 조건을 더하고 그 낱말을 문장에서 뺀 것. 조건이 없으면 p 그대로
     */
    public static ParsedQuery apply(ParsedQuery p, String query) {
        if (p.text().isEmpty()) {
            return p;
        }
        String[] w = p.text().split(" ");
        Reading r = read(w);
        boolean[] used = r.used();
        EventKind[] kindOf = r.kindOf();
        Set<EventKind> kinds = r.kinds();
        Set<Subject> subjects = r.subjects();
        List<ParsedQuery.Place> places = r.places();

        if (kinds.size() > 1 && !offersAlternatives(query)) {
            EventKind keep = first(kinds);
            for (int i = 0; i < w.length; i++) {
                if (kindOf[i] != null && kindOf[i] != keep) {
                    used[i] = false;   // 조건으로 표현되지 않은 낱말 — 의미 문장에 남는다
                }
            }
            kinds.retainAll(Set.of(keep));
        }
        if (kinds.isEmpty()) {
            unknownAlone(w, used, kinds);
        }
        if (kinds.isEmpty() && subjects.isEmpty() && places.isEmpty()) {
            return p;
        }
        String text = String.join(" ", kept(w, used));
        return p.withConditions(kinds.stream().map(Enum::name).toList(),
                subjects.stream().map(Subject::wire).toList(), places).withText(onlyFiller(text) ? "" : text);
    }

    /**
     * 낱말마다 읽은 조건 — {@link #apply} 와 원 질의를 보는 함수들({@link #offersAlternatives}, {@link #kindWordsBesides})이 같은
     * 사전·같은 순서(위치 먼저, 그다음 종류·주체)로 읽는다.
     *
     * @param used   조건 낱말로 쓴 자리
     * @param kindOf 종류 낱말로 쓴 자리의 종류(붙어 있던 오래·있는 포함) — 우선순위로 버린 종류의 낱말을 문장에 되돌릴 때 쓴다
     */
    private record Reading(boolean[] used, EventKind[] kindOf, Set<EventKind> kinds, Set<Subject> subjects,
                           List<ParsedQuery.Place> places) {
    }

    private static Reading read(String[] w) {
        boolean[] used = new boolean[w.length];
        EventKind[] kindOf = new EventKind[w.length];
        Set<EventKind> kinds = EnumSet.noneOf(EventKind.class);
        Set<Subject> subjects = EnumSet.noneOf(Subject.class);
        List<ParsedQuery.Place> places = new ArrayList<>();

        for (int i = 0; i < w.length; i++) {
            if (used[i]) {
                continue;
            }
            String t = w[i];
            EventKind kind = null;
            int end = place(w, i, places);
            if (end < 0) {
                kind = kind(w, i);
                if (kind != null) {
                    kinds.add(kind);
                    end = kind == EventKind.LOITERING && STAY_LEAD.contains(t) ? i + 1 : i;
                    if (kind == EventKind.LOITERING && i > 0 && !used[i - 1] && STAY_ADVERB.contains(w[i - 1])) {
                        used[i - 1] = true;   // "오래 머문" 의 "오래"
                        kindOf[i - 1] = kind;
                    }
                } else if (CAT.matcher(t).matches()) {
                    subjects.add(Subject.CAT);
                    end = i;
                } else if (DOG.matcher(t).matches() && !(t.startsWith("개") && i > 0 && COUNT_WORD.matcher(w[i - 1]).matches())) {
                    subjects.add(Subject.DOG);
                    end = i;
                }
            }
            if (end < 0) {
                continue;
            }
            for (int j = i; j <= end; j++) {
                used[j] = true;
                kindOf[j] = kind;
            }
            if (end + 1 < w.length && EXIST.matcher(w[end + 1]).matches()) {
                used[end + 1] = true;   // "소파 위에 있는", "넘어져 있던"
                kindOf[end + 1] = kind;
            }
            i = end;
        }
        return new Reading(used, kindOf, kinds, subjects, places);
    }

    /** 조건 낱말·잡음 낱말·수식 없는 "사람" 을 뺀 나머지(순서 그대로). */
    private static List<String> kept(String[] w, boolean[] used) {
        List<String> kept = new ArrayList<>();
        for (int i = 0; i < w.length; i++) {
            if (used[i] || NOISE.matcher(w[i]).matches() || genericPerson(w, i)) {
                continue;
            }
            kept.add(w[i]);
        }
        return kept;
    }

    /** 원 질의를 규칙 경로와 같은 정규화로 낱말로 나눈다(빈 질의 = 빈 배열). */
    private static String[] words(String query) {
        String q = TextNormalizer.normalize(query == null ? "" : query).strip();
        return q.isEmpty() ? new String[0] : q.split("\\s+");
    }

    /**
     * 질의가 <b>종류를</b> 선택지로 내는가(재검토 N1) — 원 질의의 낱말 위치로 본다. 이게 없으면 종류는 하나({@link #PRIORITY}).
     * <ul>
     *   <li>종류 낱말 자체가 -거나·-든지·-든가 로 끝난다("넘어지거나 나간", "쓰러졌든지 오래 머물렀든지").</li>
     *   <li>또는·혹은·아니면 이 서로 다른 두 종류 낱말 사이에 끼어 바로 옆에 있다("넘어진 또는 나간", "머문 아니면 지나간"). 사이의
     *       잡음 낱말(거·것·영상 …)은 건너뛴다("넘어진 거 아니면 나간 거").</li>
     * </ul>
     * 시간·사람에 붙은 선택 표현("어제 또는 오늘 들어와서 넘어진", "엄마 아니면 아빠가 들어와서 넘어진")은 종류의 선택지가 아니다. 원
     * 질의를 보는 이유: 시간 파서가 "어제 또는 그제" 의 이음말로 또는·아니면 을 남은 문장에서 뺀다. 규칙 해석과 검증기 V8 이 같은
     * 질의로 이 함수를 부른다 — 두 경로가 같은 판정.
     * 한계: 명사 + 이나("낙상이나 이동")·-든("넘어지든 나가든")은 보지 않는다 — "오전이나 오후" 같은 시간 표현과 구분이 어렵다.
     */
    static boolean offersAlternatives(String query) {
        String[] w = words(query);
        EventKind[] kindOf = read(w).kindOf();
        for (int i = 0; i < w.length; i++) {
            if (kindOf[i] != null && endsAsAlternative(w[i])) {
                return true;
            }
            if (OR_WORDS.contains(w[i])) {
                EventKind before = kindBeside(w, kindOf, i, -1);
                EventKind after = kindBeside(w, kindOf, i, 1);
                if (before != null && after != null && before != after) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean endsAsAlternative(String word) {
        String t = TRAILING_MARKS.matcher(word).replaceAll("");   // "넘어지거나," 의 뒤 기호
        return t.endsWith("거나") || t.endsWith("든지") || t.endsWith("든가");
    }

    /** i 에서 step 방향으로 잡음 낱말을 건너뛴 첫 낱말이 종류 낱말이면 그 종류, 아니면 null. */
    private static EventKind kindBeside(String[] w, EventKind[] kindOf, int i, int step) {
        for (int j = i + step; j >= 0 && j < w.length; j += step) {
            if (kindOf[j] != null) {
                return kindOf[j];
            }
            if (OR_WORDS.contains(w[j]) || !NOISE.matcher(w[j]).matches()) {
                return null;
            }
        }
        return null;
    }

    /**
     * 원 질의에서 keep 이 아닌 종류로 읽힌 낱말, 질의 순서대로(재검토 S1) — 규칙 해석이 우선순위로 종류를 버릴 때 의미 문장에 되돌리는
     * 것과 같은 범위(종류 낱말과 거기 붙은 오래·한참·있는·있던). 검증기 V8 이 LLM 결과의 종류를 줄일 때 이 낱말을 text 에 되살린다.
     * keep 이 UNKNOWN_DETECTED 가 아니면 낯선·모르는 사람 표현도 넣는다 — 규칙은 다른 종류가 있으면 그 말을 문장에 남긴다("모르는
     * 사람이 넘어진" → FALL + "모르는 사람이").
     */
    static List<String> kindWordsBesides(String query, EventKind keep) {
        String[] w = words(query);
        Reading r = read(w);
        EventKind[] kindOf = r.kindOf();
        int[] unknown = keep == EventKind.UNKNOWN_DETECTED ? null : unknownSpan(w, r.used());
        if (unknown != null) {
            for (int i = unknown[0]; i <= unknown[1]; i++) {
                kindOf[i] = EventKind.UNKNOWN_DETECTED;
            }
        }
        List<String> out = new ArrayList<>();
        for (int i = 0; i < w.length; i++) {
            if (kindOf[i] != null && kindOf[i] != keep) {
                out.add(w[i]);
            }
        }
        return out;
    }

    /**
     * 조건이 걸린 해석의 문장에서 잡음 낱말(의문사·전체 낱말·검색 요청 낱말)과 수식 없는 "사람" 을 뺀다 — 규칙 해석이 조건이 잡힌
     * 질의에 하는 것과 같은 단계. 검증기 V8 이 LLM 의 text 에 적용한다(재검토 S1: "누가" 를 남겨도 규칙과 같은 결과).
     */
    static String withoutFiller(String text) {
        String[] w = words(text);
        return String.join(" ", kept(w, new boolean[w.length]));
    }

    /** kinds 중 {@link #PRIORITY} 가 가장 앞선 것. */
    static EventKind first(java.util.Collection<EventKind> kinds) {
        return PRIORITY.stream().filter(kinds::contains).findFirst().orElseThrow();
    }

    /**
     * 조건을 뺀 뒤 남은 문장이 기능어뿐인가 — 낱말마다 잡음(의문사·전체 낱말 포함)·수 표현·1음절·글자 없는 기호 중 하나. 빈 문장도 참.
     * 참이면 의미 문장으로 쓰지 않는다("누가", "두", "다" 를 임베딩하면 아무 이벤트와 비슷한 점수가 나온다, 검토 S3). 1음절 낱말("애",
     * "옷")도 혼자서는 버린다 — 다른 낱말과 함께면 남는다("빨간 옷").
     */
    static boolean onlyFiller(String text) {
        for (String t : text.strip().split("\\s+")) {
            if (!(t.isEmpty() || NOISE.matcher(t).matches() || COUNT_WORD.matcher(t).matches() || COUNTER.matcher(t).matches()
                    || t.codePointCount(0, t.length()) == 1 || t.codePoints().noneMatch(Character::isLetterOrDigit))) {
                return false;
            }
        }
        return true;
    }

    /** 수식 없는 "사람"(앞이 낯선·모르는·보는 등이 아님). */
    private static boolean genericPerson(String[] w, int i) {
        return PERSON_NOUN.matcher(w[i]).matches()
                && (i == 0 || !(UNKNOWN_LEAD.contains(w[i - 1]) || w[i - 1].equals("보는") || w[i - 1].endsWith("된")
                        || w[i - 1].endsWith("않은")));
    }

    /** i 에서 시작하는 종류 낱말. */
    private static EventKind kind(String[] w, int i) {
        String t = w[i];
        if (STAY_LEAD.contains(t) && i + 1 < w.length && EXIST.matcher(w[i + 1]).matches()) {
            return EventKind.LOITERING;   // "앉아 있는", "오래 있던"
        }
        if (FALL.stream().anyMatch(t::startsWith)) {
            return EventKind.FALL;
        }
        if (LOITERING.stream().anyMatch(t::startsWith)) {
            return EventKind.LOITERING;
        }
        if (TRANSIT.stream().anyMatch(t::startsWith)) {
            return EventKind.TRANSIT;
        }
        return null;
    }

    /**
     * i 에서 시작하는 위치 표현을 places 에 더하고 마지막 낱말 위치를 돌려준다. 위치가 아니면 -1.
     */
    private static int place(String[] w, int i, List<ParsedQuery.Place> places) {
        String t = w[i];
        for (Furniture f : SearchVocabulary.FURNITURE) {
            for (String word : f.words()) {
                if (!t.startsWith(word)) {
                    continue;
                }
                var tail = PLACE_TAIL.matcher(t.substring(word.length()));
                if (!tail.matches()) {
                    continue;
                }
                int end = i;
                String rel = tail.group(1);
                if (rel == null && i + 1 < w.length) {
                    var next = RELATION_WORD.matcher(w[i + 1]);
                    if (next.matches()) {
                        rel = next.group(1);
                        end = i + 1;
                    }
                }
                places.add(new ParsedQuery.Place(f.classId(), relation(rel)));
                return end;
            }
        }
        return -1;
    }

    private static String relation(String word) {
        if ("위".equals(word)) {
            return Relation.ON.name();
        }
        if ("앞".equals(word)) {
            return Relation.IN_FRONT.name();
        }
        return null;   // 근처·옆·주변·관계 낱말 없음 = 관계 무관
    }

    /** 조건으로 쓰지 않은 낱말 중 첫 낯선·모르는·처음 보는 사람 표현의 [시작, 끝], 없으면 null. */
    private static int[] unknownSpan(String[] w, boolean[] used) {
        for (int i = 0; i < w.length; i++) {
            if (used[i]) {
                continue;
            }
            if (UNKNOWN_GLUED.matcher(w[i]).matches()) {
                return new int[] {i, i};
            } else if (UNKNOWN_LEAD.contains(w[i]) && i + 1 < w.length && PERSON_NOUN.matcher(w[i + 1]).matches()) {
                return new int[] {i, i + 1};
            } else if (w[i].equals("처음") && i + 2 < w.length && w[i + 1].equals("보는")
                    && PERSON_NOUN.matcher(w[i + 2]).matches()) {
                return new int[] {i, i + 2};
            }
        }
        return null;
    }

    /** 낯선·모르는 사람이 남은 말의 전부(잡음 제외)면 UNKNOWN_DETECTED 로 보고 그 낱말을 쓴 것으로 표시한다. */
    private static void unknownAlone(String[] w, boolean[] used, Set<EventKind> kinds) {
        int[] span = unknownSpan(w, used);
        if (span == null) {
            return;
        }
        int start = span[0];
        int end = span[1];
        for (int i = 0; i < w.length; i++) {
            if ((i < start || i > end) && !used[i] && !NOISE.matcher(w[i]).matches()) {
                return;   // 다른 말이 있다 — 의미 검색에 맡긴다
            }
        }
        kinds.add(EventKind.UNKNOWN_DETECTED);
        for (int i = start; i <= end; i++) {
            used[i] = true;
        }
    }
}
