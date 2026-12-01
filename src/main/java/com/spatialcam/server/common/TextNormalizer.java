package com.spatialcam.server.common;

import java.text.Normalizer;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * 사용자가 입력한 짧은 글(검색어·사람 이름)의 정규화 — 검색 파서와 프로필 이름 검증이 <b>같은 규칙</b>을 쓰게 한 곳에 둔다
 * (6-3 A 검토 N-5: profile → search 의존 제거).
 *
 * <ol>
 *   <li>NFC — 조합형 자모(U+1100…)로 입력된 한글을 완성형으로. 호환 자모(ㄱ U+3131)는 바꾸지 않는다(NFKC 와 다름 — 검색 파서가
 *       "ㅋㅋ" 같은 입력을 망가뜨리지 않게).</li>
 *   <li>보이지 않는 글자 제거 — 형식 문자(\p{Cf}: U+200B 폭 없는 공백, U+FEFF BOM, U+200D …), 제어 문자(\p{Cc}, 단 줄바꿈·탭류는
 *       공백으로), 한글 채움 문자(U+3164, U+115F, U+1160, U+FFA0). 이것들로만 된 이름은 화면에 안 보이는 이름이 된다(검토 S-2).</li>
 *   <li>전각 ASCII(U+FF01–FF5E)를 반각으로.</li>
 *   <li>모든 공백 문자(\p{Z}: NBSP·U+2007·U+202F·전각 공백 …)를 보통 공백으로 — isBlank·strip 이 공백으로 보지 않는 문자라
 *       공백뿐인 이름이 검증을 통과하던 문제(검토 M1).</li>
 * </ol>
 */
public final class TextNormalizer {

    /** 공백으로 바꿀 제어 문자(줄바꿈·탭류, NEL). 나머지 제어 문자는 지운다. */
    private static final Pattern CONTROL_SPACES = Pattern.compile("[\\t\\n\\x0B\\f\\r\\u0085]");
    private static final Pattern INVISIBLE = Pattern.compile("[\\p{Cf}\\p{Cc}\\u3164\\u115F\\u1160\\uFFA0]");
    private static final Pattern SPACES = Pattern.compile("\\p{Z}");

    private TextNormalizer() {
    }

    /** 위 규칙의 정규화. 앞뒤 공백은 남긴다(호출하는 쪽이 strip). null 이면 "". */
    public static String normalize(String text) {
        if (text == null) {
            return "";
        }
        String s = Normalizer.normalize(text, Normalizer.Form.NFC);
        s = CONTROL_SPACES.matcher(s).replaceAll(" ");
        s = INVISIBLE.matcher(s).replaceAll("");
        StringBuilder b = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            b.append(c >= '！' && c <= '～' ? (char) (c - 0xFEE0) : c);
        }
        // 보이지 않는 글자를 지우거나 전각을 바꾼 뒤 새로 붙은 조합(자모 사이의 U+200D 를 지운 경우 등)도 완성형으로
        return Normalizer.normalize(SPACES.matcher(b).replaceAll(" "), Normalizer.Form.NFC);
    }

    /**
     * 사람 이름 비교 키: 정규화 + 앞뒤 공백 제거 + 소문자(Locale.ROOT). 키가 같은 이름("Jisu"/"jisu", "엄마"/"엄마 ", NFC/NFD,
     * 전각/반각)은 검색에서 같은 사람 조건으로 묶인다(검토 S-1). 빈 문자열이면 이름이 아니다.
     */
    public static String nameKey(String name) {
        return normalize(name).strip().toLowerCase(Locale.ROOT);
    }
}
