package com.spatialcam.server.search;

/**
 * 한국어 조사 고르기 (rag_design 16절 미결 7). 앞말의 마지막 글자가 한글 음절이면 받침 유무로 고르고, 영문·숫자·기호로
 * 끝나면 읽는 법을 확정할 수 없으므로 병기한다("Tom이(가)"). 숫자를 읽어서 고르지 않는 이유: "3" 은 "삼"(받침)이지만
 * "셋"으로도 읽히고, 영문은 발음 규칙이 없다 — 틀린 조사보다 병기가 낫다.
 */
public enum KoreanJosa {

    I_GA("이", "가"),
    EUN_NEUN("은", "는"),
    EUL_REUL("을", "를"),
    GWA_WA("과", "와");

    private static final char HANGUL_FIRST = '가';
    private static final char HANGUL_LAST = '힣';
    private static final int JONGSEONG_COUNT = 28;

    private final String withFinal;
    private final String withoutFinal;

    KoreanJosa(String withFinal, String withoutFinal) {
        this.withFinal = withFinal;
        this.withoutFinal = withoutFinal;
    }

    /** 앞말 + 조사. 앞말이 비어 있으면 그대로 돌려준다. */
    public String attachTo(String word) {
        if (word == null || word.isEmpty()) {
            return word;
        }
        char last = word.charAt(word.length() - 1);
        if (last < HANGUL_FIRST || last > HANGUL_LAST) {
            return word + withFinal + "(" + withoutFinal + ")";
        }
        boolean hasFinal = (last - HANGUL_FIRST) % JONGSEONG_COUNT != 0;
        return word + (hasFinal ? withFinal : withoutFinal);
    }
}
