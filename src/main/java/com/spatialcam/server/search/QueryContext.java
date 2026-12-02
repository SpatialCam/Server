package com.spatialcam.server.search;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Objects;

/**
 * 해석할 질의 하나.
 *
 * @param query     검증·정규화된 검색어(1–200 code point — 컨트롤러·서비스가 이미 확인)
 * @param reference 상대 표현("어제", "최근")의 기준 시각 — <b>항상 채운다</b>(운영은 서비스의 시계, 평가는 referenceTime). 그래야
 *                  primary 와 fallback 이 같은 "지금" 으로 해석해 같은 질의의 결과가 갈리지 않는다
 * @param names     이 사용자의 등록 이름(대표 표기, nameKey 중복 없음 — 서비스가 묶는다)
 */
public record QueryContext(String query, Instant reference, List<String> names) {

    public QueryContext {
        Objects.requireNonNull(query, "query");
        Objects.requireNonNull(reference, "reference");
        names = List.copyOf(names);
    }

    public QueryContext(String query, Instant reference, Collection<String> names) {
        this(query, reference, List.copyOf(names));
    }

    /** 질의·이름은 사생활 정보 — 길이·개수만(12절). */
    @Override
    public String toString() {
        return "QueryContext[length=" + query.codePointCount(0, query.length()) + ", reference=" + reference
                + ", names=" + names.size() + "]";
    }
}
