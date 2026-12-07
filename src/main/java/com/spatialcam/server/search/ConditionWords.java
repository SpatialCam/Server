package com.spatialcam.server.search;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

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
 *   <li>낱말(띄어쓰기 단위)마다 본다. 종류: 넘어·쓰러·낙상·자빠 → FALL, 머무·머물·머문·체류·서성 / 앉아·오래·가만히 + 있- → LOITERING,
 *       지나가·나가·들어오·이동 → TRANSIT. 앞부분이 맞으면 낱말 전체를 조건으로 본다("넘어진", "머물던").</li>
 *   <li>주체: 고양이·냥이·반려묘 → cat, 강아지·멍멍이·반려견·개 → dog(+ 붙은 조사). 숫자 뒤의 "개"(두 개)는 단위라 건너뛴다.
 *       사람(person)은 규칙으로 걸지 않는다 — 거의 모든 이벤트가 사람이라 조건이 결과를 좁히지 않고 "모르는 사람이" 같은 수식을 해친다.</li>
 *   <li>위치: 가구 낱말 + (위·앞·근처·옆) + 조사. 관계는 위 = ON, 앞 = IN_FRONT, 그 밖(근처·옆·"소파에서")은 관계 무관(null).
 *       "소파 위에서" 처럼 띄어 쓴 관계 낱말도 같이 뺀다. "TV를"(목적어)·"침대보" 처럼 다른 조사·낱말이 붙으면 위치가 아니다.</li>
 *   <li>조건 낱말 바로 뒤의 "있는·있던" 은 조건의 일부로 같이 뺀다("소파 위에 있는", "넘어져 있던").</li>
 *   <li>낯선·모르는·처음 보는·미등록 + 사람 → UNKNOWN_DETECTED, <b>다른 종류 조건이 없고 그 말이 질의의 전부일 때만</b>(잡음 낱말 제외).
 *       "모르는 사람이 넘어진" 은 FALL 이고 "모르는 사람이" 는 문장에 남는다 — 감지 카드는 넘어짐의 속성이 아니다.</li>
 *   <li>조건이 하나라도 잡히면 잡음 낱말(영상·장면·모습·찾아줘 …)과 수식 없는 "사람" 을 문장에서 뺀다. 남는 게 없으면 필터만 질의.
 *       조건이 없으면 문장을 건드리지 않는다(이 기능 이전과 같다).</li>
 * </ul>
 * 한계: 부정("안 넘어진"), 길이 조건("10분 넘게"), 띄어쓰기가 크게 다른 표현은 모른다 — interpreted 로 사용자가 확인한다.
 */
public final class ConditionWords {

    private ConditionWords() {
    }

    private static final List<String> FALL = List.of("넘어", "쓰러", "낙상", "자빠");
    private static final List<String> LOITERING = List.of("머무", "머물", "머문", "머뭄", "체류", "서성", "앉아있", "오래있",
            "가만히있");
    private static final List<String> TRANSIT = List.of("지나가", "지나간", "지나갔", "지나감", "지나쳐", "지나다니", "나가", "나간",
            "나갔", "나감", "들어오", "들어온", "들어왔", "들어옴", "들어가", "들어간", "들어갔", "이동");

    /** "앉아 있는" 처럼 띄어 쓴 체류 표현의 앞 낱말 — 뒤가 있- 일 때만. */
    private static final Set<String> STAY_LEAD = Set.of("앉아", "오래", "가만히", "한참");
    /** 체류 낱말 앞의 길이 수식("오래 머문") — 조건의 일부. */
    private static final Set<String> STAY_ADVERB = Set.of("오래", "한참", "계속", "오랫동안", "가만히");

    private static final Pattern EXIST = Pattern.compile("있(?:는|던|었던|을|다|었다|음|어|고)?");
    private static final String PARTICLE = "(?:들)?(?:이랑|한테|에게|이가|가|이|를|을|는|은|도|랑|와|과|만|의)?";
    private static final Pattern CAT = Pattern.compile("(?:고양이|냥이|반려묘)" + PARTICLE);
    private static final Pattern DOG = Pattern.compile("(?:강아지|멍멍이|반려견|개)" + PARTICLE);
    private static final Pattern COUNT_WORD = Pattern.compile("\\d+|한|두|세|네|다섯|여섯|일곱|여덟|아홉|열|몇|여러");

    private static final String PLACE_PARTICLE = "(?:에서는|에서도|에서|에는|에도|에|의|으로|로|쪽|서)?";
    /** 가구 낱말 뒤에 붙을 수 있는 것 — 관계 낱말 + 조사. 그 밖이 붙으면 위치가 아니다. */
    private static final Pattern PLACE_TAIL = Pattern.compile("(위|앞|근처|옆|주변)?" + PLACE_PARTICLE);
    /** 띄어 쓴 관계 낱말. */
    private static final Pattern RELATION_WORD = Pattern.compile("(위|앞|근처|옆|주변)" + PLACE_PARTICLE);

    private static final Pattern PERSON_NOUN = Pattern.compile("사람(?:들)?(?:이|을|은|는|만|의|도|가|이랑|랑)?");
    private static final Set<String> UNKNOWN_LEAD = Set.of("낯선", "모르는", "미등록", "외부");
    private static final Pattern UNKNOWN_GLUED = Pattern.compile("(?:낯선|모르는)사람(?:들)?(?:이|을|은|는|만|의|도|가)?|외부인"
            + "(?:들)?(?:이|을|은|는|만|의|도|가)?");
    private static final Pattern NOISE = Pattern.compile(
            "(?:영상|장면|모습|화면|기록|순간|거|것|때|찾아줘|찾아|줘|보여줘|보여|찾기|검색|좀)(?:들)?(?:을|를|이|가|은|는|만|도)?");

    /**
     * @return p 에 규칙 조건을 더하고 그 낱말을 문장에서 뺀 것. 조건이 없으면 p 그대로
     */
    public static ParsedQuery apply(ParsedQuery p) {
        if (p.text().isEmpty()) {
            return p;
        }
        String[] w = p.text().split(" ");
        boolean[] used = new boolean[w.length];
        Set<EventKind> kinds = EnumSet.noneOf(EventKind.class);
        Set<Subject> subjects = EnumSet.noneOf(Subject.class);
        List<ParsedQuery.Place> places = new ArrayList<>();

        for (int i = 0; i < w.length; i++) {
            if (used[i]) {
                continue;
            }
            String t = w[i];
            int end = place(w, i, places);
            if (end < 0) {
                EventKind kind = kind(w, i);
                if (kind != null) {
                    kinds.add(kind);
                    end = kind == EventKind.LOITERING && STAY_LEAD.contains(t) ? i + 1 : i;
                    if (kind == EventKind.LOITERING && i > 0 && !used[i - 1] && STAY_ADVERB.contains(w[i - 1])) {
                        used[i - 1] = true;   // "오래 머문" 의 "오래"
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
            }
            if (end + 1 < w.length && EXIST.matcher(w[end + 1]).matches()) {
                used[end + 1] = true;   // "소파 위에 있는", "넘어져 있던"
            }
            i = end;
        }

        if (kinds.isEmpty()) {
            unknownAlone(w, used, kinds);
        }
        if (kinds.isEmpty() && subjects.isEmpty() && places.isEmpty()) {
            return p;
        }
        List<String> kept = new ArrayList<>();
        for (int i = 0; i < w.length; i++) {
            if (used[i] || NOISE.matcher(w[i]).matches() || (genericPerson(w, i))) {
                continue;
            }
            kept.add(w[i]);
        }
        return p.withConditions(kinds.stream().map(Enum::name).toList(),
                subjects.stream().map(Subject::wire).toList(), places).withText(String.join(" ", kept));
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

    /** 낯선·모르는 사람이 남은 말의 전부(잡음 제외)면 UNKNOWN_DETECTED 로 보고 그 낱말을 쓴 것으로 표시한다. */
    private static void unknownAlone(String[] w, boolean[] used, Set<EventKind> kinds) {
        int start = -1;
        int end = -1;
        for (int i = 0; i < w.length && start < 0; i++) {
            if (used[i]) {
                continue;
            }
            if (UNKNOWN_GLUED.matcher(w[i]).matches()) {
                start = i;
                end = i;
            } else if (UNKNOWN_LEAD.contains(w[i]) && i + 1 < w.length && PERSON_NOUN.matcher(w[i + 1]).matches()) {
                start = i;
                end = i + 1;
            } else if (w[i].equals("처음") && i + 2 < w.length && w[i + 1].equals("보는")
                    && PERSON_NOUN.matcher(w[i + 2]).matches()) {
                start = i;
                end = i + 2;
            }
        }
        if (start < 0) {
            return;
        }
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
