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
 * @param caller    요청한 사용자 id(외부 해석기의 사용자별 상한용), 모르면 null — 상한 없이 전체 상한만
 * @param remote    외부 해석기(LLM)를 불러도 되는가. false 면 규칙 해석만(카메라가 없는 사용자 — 검색어를 밖으로 보낼 이유가 없다, 검토 S-5)
 */
public record QueryContext(String query, Instant reference, List<String> names, Long caller, boolean remote) {

    public QueryContext {
        Objects.requireNonNull(query, "query");
        Objects.requireNonNull(reference, "reference");
        names = List.copyOf(names);
    }

    public QueryContext(String query, Instant reference, Collection<String> names) {
        this(query, reference, List.copyOf(names), null, true);
    }

    /** 질의·이름은 사생활 정보 — 길이·개수만(12절). */
    @Override
    public String toString() {
        return "QueryContext[length=" + query.codePointCount(0, query.length()) + ", reference=" + reference
                + ", names=" + names.size() + ", remote=" + remote + "]";
    }
}
