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
 * @param people   검색어에서 찾은 등록 이름(질의에 나온 순서, 중복 없음) — 사람 필터(6-3 A, OR). 없으면 빈 목록. 이름이므로 로그 금지
 */
public record ParsedQuery(Instant from, Instant to, SortedSet<Integer> hoursKst, String text, List<String> people) {

    public ParsedQuery {
        if ((from == null) != (to == null)) {
            throw new IllegalArgumentException("from and to come together");
        }
        hoursKst = hoursKst == null ? null : java.util.Collections.unmodifiableSortedSet(new TreeSet<>(hoursKst));
        text = text == null ? "" : text;
        people = people == null ? List.of() : List.copyOf(people);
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
                + ", people=" + people.size() + "]";
    }
}
