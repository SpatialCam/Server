package com.spatialcam.server.common;

import static org.assertj.core.api.Assertions.assertThat;

import java.text.Normalizer;

import org.junit.jupiter.api.Test;

/** 검색어·이름 공용 정규화(6-3 A 검토 M1·S-1·S-2·N-5). */
class TextNormalizerTests {

    @Test
    void unicodeSpacesBecomeSpacesAndInvisibleCharactersDisappear() {
        assertThat(TextNormalizer.normalize(" 엄마  ")).isEqualTo(" 엄마  ");
        // 보이지 않는 글자뿐인 이름 → 빈 이름
        for (String invisible : new String[] {"​", "﻿", "ㅤ", "ᅟᅠ", "ﾠ", "\u0085", "‍"}) {
            assertThat(TextNormalizer.normalize(invisible).strip()).as("U+%04X", (int) invisible.charAt(0)).isEmpty();
        }
        assertThat(TextNormalizer.normalize("엄​마")).isEqualTo("엄마");
    }

    @Test
    void lineBreaksAndTabsStayWordSeparators() {
        assertThat(TextNormalizer.normalize("어제\t넘어진\n사람")).isEqualTo("어제 넘어진 사람");
    }

    @Test
    void fullWidthAsciiAndDecomposedHangulAreFolded() {
        assertThat(TextNormalizer.normalize("３시 Ｊｉｓｕ")).isEqualTo("3시 Jisu");
        assertThat(TextNormalizer.normalize(Normalizer.normalize("엄마", Normalizer.Form.NFD))).isEqualTo("엄마");
        assertThat(TextNormalizer.normalize("ㅋㅋ")).isEqualTo("ㅋㅋ");                   // 호환 자모는 그대로(NFKC 아님)
        assertThat(TextNormalizer.normalize(null)).isEmpty();
    }

    /** 검토 S-1: 비교 키가 같으면 같은 사람 조건. */
    @Test
    void nameKeysTreatCaseSpacingAndFormsAlike() {
        assertThat(TextNormalizer.nameKey("Jisu")).isEqualTo(TextNormalizer.nameKey("jisu"))
                .isEqualTo(TextNormalizer.nameKey("ＪＩＳＵ"));
        assertThat(TextNormalizer.nameKey("엄마")).isEqualTo(TextNormalizer.nameKey("엄마 "))
                .isEqualTo(TextNormalizer.nameKey(Normalizer.normalize("엄마", Normalizer.Form.NFD)))
                .isEqualTo(TextNormalizer.nameKey(" 엄마​"));
        assertThat(TextNormalizer.nameKey("ㅤ")).isEmpty();
    }
}
