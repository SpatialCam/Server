package com.spatialcam.server.search;

import java.util.Objects;

/**
 * 해석 결과 + 누가 해석했는지. 질의의 뜻({@link ParsedQuery})과 출처를 나눠, ParsedQuery 의 모양·REST 의 interpreted 는 그대로 둔다.
 *
 * @param parsed         해석된 조건
 * @param source         해석한 구현
 * @param fallbackReason {@link Source#FALLBACK} 일 때만 — primary 가 왜 쓰이지 않았나
 */
public record Interpretation(ParsedQuery parsed, Source source, FallbackReason fallbackReason) {

    public enum Source { RULE, LLM, FALLBACK }

    public enum FallbackReason { ERROR, TIMEOUT, INVALID, BUSY }

    public Interpretation {
        Objects.requireNonNull(parsed, "parsed");
        Objects.requireNonNull(source, "source");
        if ((source == Source.FALLBACK) != (fallbackReason != null)) {
            throw new IllegalArgumentException("fallbackReason is set exactly when source is FALLBACK");
        }
    }

    public static Interpretation rule(ParsedQuery parsed) {
        return new Interpretation(parsed, Source.RULE, null);
    }

    /** 로그용 한 단어: rule · llm · fallback(timeout) 등. */
    public String label() {
        String s = source.name().toLowerCase(java.util.Locale.ROOT);
        return fallbackReason == null ? s : s + "(" + fallbackReason.name().toLowerCase(java.util.Locale.ROOT) + ")";
    }
}
