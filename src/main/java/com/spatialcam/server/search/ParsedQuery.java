package com.spatialcam.server.search;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.SortedSet;
import java.util.TreeSet;

/**
 * 검색어 해석 결과 (rag_design 8.1). 시간 조건은 Qdrant 필터로, 나머지 문장은 의미 검색(임베딩) 입력으로 쓴다.
 * 응답의 {@code interpreted}("이렇게 이해했어요")는 이 값으로 만든다 — {@link #fromKst()} 등.
 *
 * <p>개인정보: {@link #text()} 는 검색어의 일부다(사람 이름이 들어 있을 수 있다). 로그에 남기지 않는다 — toString 도 길이만.
 *
 * @param from     발생 시각 하한(포함), 날짜 조건이 없으면 null
 * @param to       발생 시각 상한(제외), 날짜 조건이 없으면 null
 * @param hoursKst 허용하는 KST 시(0–23) 목록, 시간대 조건이 없으면 null. 자정을 넘는 시간대도 값 목록이라 그대로 표현된다
 *                 (QdrantClient.SearchFilter 의 hour_kst match any 와 같은 규칙)
 * @param text     시간 표현·사람 이름을 뺀 나머지(공백 정리). 비면 "필터만 질의"(8.4)
 * @param people   검색어에서 찾은 등록 이름(질의에 나온 순서, 중복 없음) — 사람 필터(6-3 A). 없으면 빈 목록. 이름이므로 로그 금지
 * @param peopleMode 여러 이름을 어떻게 거나 — {@link PeopleMode#ANY}(누구라도, 기본) / {@link PeopleMode#ALL}(한 이벤트에 모두 —
 *                   "함께·같이·둘이", 사용자 결정 12-04). 이름이 2개 미만이면 항상 ANY 로 정규화(한 사람의 ALL = ANY)
 * @param types    이벤트 종류 조건(검색 조건 필터 12-08) — {@link SearchVocabulary.EventKind} 이름. 없으면 빈 목록(조건 없음).
 *                 해석기가 낸 값 그대로 담는다 — 목록 밖 값은 {@link InterpretationValidator} 가 버린다. 정렬·중복 제거로 정규화
 * @param subjects 주체 조건 — {@link SearchVocabulary.Subject#wire()}(person·cat·dog). 없으면 빈 목록. 정규화는 types 와 같다
 * @param places   가구 기준 위치 조건(여러 개면 ANY). 없으면 빈 목록. classId 순 정렬·중복 제거, 같은 가구에 관계 무관(null)이
 *                 있으면 그 가구의 ON·IN_FRONT 는 뺀다(무관이 이미 덮는다)
 */
public record ParsedQuery(Instant from, Instant to, SortedSet<Integer> hoursKst, String text, List<String> people,
                          PeopleMode peopleMode, List<String> types, List<String> subjects, List<Place> places) {

    /** 여러 이름의 결합. REST interpreted.peopleMode 에 이름 그대로 나간다. */
    public enum PeopleMode { ANY, ALL }

    /**
     * 가구 기준 위치 조건 하나.
     *
     * @param classId  가구 COCO id(event_places.class_id)
     * @param relation "ON" | "IN_FRONT" | null(관계 무관). 목록 밖 값은 검증기가 버린다
     */
    public record Place(int classId, String relation) {
    }

    private static final java.util.Comparator<Place> PLACE_ORDER = java.util.Comparator.comparingInt(Place::classId)
            .thenComparing(Place::relation, java.util.Comparator.nullsFirst(java.util.Comparator.naturalOrder()));

    public ParsedQuery {
        if ((from == null) != (to == null)) {
            throw new IllegalArgumentException("from and to come together");
        }
        hoursKst = hoursKst == null ? null : java.util.Collections.unmodifiableSortedSet(new TreeSet<>(hoursKst));
        text = text == null ? "" : text;
        people = people == null ? List.of() : List.copyOf(people);
        peopleMode = peopleMode == null || people.size() < 2 ? PeopleMode.ANY : peopleMode;
        types = canonical(types);
        subjects = canonical(subjects);
        places = canonicalPlaces(places);
    }

    /** 종류·주체·위치 조건 없이(이 기능 이전의 모양). */
    public ParsedQuery(Instant from, Instant to, SortedSet<Integer> hoursKst, String text, List<String> people,
                       PeopleMode peopleMode) {
        this(from, to, hoursKst, text, people, peopleMode, List.of(), List.of(), List.of());
    }

    private static List<String> canonical(List<String> values) {
        return values == null ? List.of()
                : values.stream().filter(java.util.Objects::nonNull).distinct().sorted().toList();
    }

    private static List<Place> canonicalPlaces(List<Place> places) {
        if (places == null) {
            return List.of();
        }
        java.util.Set<Integer> anyRelation = new java.util.HashSet<>();
        places.stream().filter(p -> p != null && p.relation() == null).forEach(p -> anyRelation.add(p.classId()));
        return places.stream()
                .filter(p -> p != null && (p.relation() == null || !anyRelation.contains(p.classId())))
                .distinct().sorted(PLACE_ORDER).toList();
    }

    /** 같은 조건, 다른 의미 문장. */
    public ParsedQuery withText(String newText) {
        return new ParsedQuery(from, to, hoursKst, newText, people, peopleMode, types, subjects, places);
    }

    /** 같은 조건, 다른 사람 목록(등록 표기로 바꿀 때). */
    public ParsedQuery withPeople(List<String> newPeople) {
        return new ParsedQuery(from, to, hoursKst, text, newPeople, peopleMode, types, subjects, places);
    }

    /** 같은 시간·사람·문장, 다른 종류·주체·위치 조건. */
    public ParsedQuery withConditions(List<String> newTypes, List<String> newSubjects, List<Place> newPlaces) {
        return new ParsedQuery(from, to, hoursKst, text, people, peopleMode, newTypes, newSubjects, newPlaces);
    }

    /** 종류·주체·위치 조건이 하나라도 있는가 — 완화 임계 τ′ 판단과 "조건 없는 질의" 판단의 입력. */
    public boolean hasEventConditions() {
        return !types.isEmpty() || !subjects.isEmpty() || !places.isEmpty();
    }

    /** 여러 이름 = 누구라도(ANY). */
    public ParsedQuery(Instant from, Instant to, SortedSet<Integer> hoursKst, String text, List<String> people) {
        this(from, to, hoursKst, text, people, PeopleMode.ANY);
    }

    /** 한 이벤트에 모든 사람이 있어야 하는가(ALL, 이름 2개 이상). */
    public boolean requiresEveryone() {
        return peopleMode == PeopleMode.ALL;
    }

    /** 사람 조건 없이. */
    public ParsedQuery(Instant from, Instant to, SortedSet<Integer> hoursKst, String text) {
        this(from, to, hoursKst, text, List.of());
    }

    /** 사람 조건이 있는가 — 완화된 임계 τ' 판단의 입력(8.3). */
    public boolean hasPeople() {
        return !people.isEmpty();
    }

    /** 날짜 범위 조건이 있는가. */
    public boolean hasDateRange() {
        return from != null;
    }

    /** 사용자가 시간 조건(날짜 또는 시간대)을 명시했는가 — 완화된 임계 τ' 판단의 입력(8.3). */
    public boolean hasTimeCondition() {
        return from != null || hoursKst != null;
    }

    /** 의미 문장이 없다(글자·숫자가 하나도 없음 — "?", "!" 만 남은 경우 포함) → 벡터 검색 없이 필터만(8.4). */
    public boolean filterOnly() {
        return text.codePoints().noneMatch(Character::isLetterOrDigit);
    }

    public OffsetDateTime fromKst() {
        return from == null ? null : from.atZone(QueryParser.KST).toOffsetDateTime();
    }

    public OffsetDateTime toKst() {
        return to == null ? null : to.atZone(QueryParser.KST).toOffsetDateTime();
    }

    /** interpreted.hours — 오름차순, 조건이 없으면 null. */
    public List<Integer> hoursList() {
        return hoursKst == null ? null : List.copyOf(hoursKst);
    }

    @Override
    public String toString() {
        return "ParsedQuery[from=" + from + ", to=" + to + ", hoursKst=" + hoursKst + ", textLength=" + text.length()
                + ", people=" + people.size() + ", peopleMode=" + peopleMode + ", types=" + shown(types, t -> SearchVocabulary.EventKind.of(t).isPresent())
                + ", subjects=" + shown(subjects, x -> SearchVocabulary.Subject.of(x).isPresent())
                + ", places=" + places.stream().map(pl -> pl.classId() + "/" + (pl.relation() == null ? "any"
                        : SearchVocabulary.Relation.of(pl.relation()).isPresent() ? pl.relation() : "?")).toList() + "]";
    }

    /** 어휘 안의 값만 그대로, 밖의 값(검증 전 해석기 출력 — 무엇이 들었을지 모른다)은 "?" 로. */
    private static List<String> shown(List<String> values, java.util.function.Predicate<String> known) {
        return values.stream().map(v -> known.test(v) ? v : "?").toList();
    }
}
