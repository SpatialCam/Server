package com.spatialcam.server.search;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class KoreanJosaTests {

    @Test
    void finalConsonantPicksTheFirstForm() {
        assertThat(KoreanJosa.I_GA.attachTo("민준")).isEqualTo("민준이");
        assertThat(KoreanJosa.EUN_NEUN.attachTo("사람")).isEqualTo("사람은");
        assertThat(KoreanJosa.EUL_REUL.attachTo("고양이 2명")).isEqualTo("고양이 2명을");
        assertThat(KoreanJosa.GWA_WA.attachTo("아빠랑 엄마의 집")).isEqualTo("아빠랑 엄마의 집과");
    }

    @Test
    void openSyllablePicksTheSecondForm() {
        assertThat(KoreanJosa.I_GA.attachTo("엄마")).isEqualTo("엄마가");
        assertThat(KoreanJosa.EUN_NEUN.attachTo("강아지")).isEqualTo("강아지는");
        assertThat(KoreanJosa.EUL_REUL.attachTo("강아지 2마리")).isEqualTo("강아지 2마리를");
        assertThat(KoreanJosa.GWA_WA.attachTo("아빠")).isEqualTo("아빠와");
    }

    @Test
    void hangulBoundariesAreSyllablesOnly() {
        assertThat(KoreanJosa.I_GA.attachTo("가")).isEqualTo("가가");    // U+AC00, 받침 없음
        assertThat(KoreanJosa.I_GA.attachTo("힣")).isEqualTo("힣이");    // U+D7A3, 받침 ㅎ
        assertThat(KoreanJosa.I_GA.attachTo("ㄱ")).isEqualTo("ㄱ이(가)");  // 자모는 음절이 아니다
    }

    @Test
    void latinDigitsAndSymbolsGetBothForms() {
        assertThat(KoreanJosa.I_GA.attachTo("Tom")).isEqualTo("Tom이(가)");
        assertThat(KoreanJosa.EUN_NEUN.attachTo("방3")).isEqualTo("방3은(는)");
        assertThat(KoreanJosa.EUL_REUL.attachTo("엄마)")).isEqualTo("엄마)을(를)");
        assertThat(KoreanJosa.GWA_WA.attachTo("R2")).isEqualTo("R2과(와)");
    }

    @Test
    void emptyWordIsLeftAlone() {
        assertThat(KoreanJosa.I_GA.attachTo("")).isEmpty();
        assertThat(KoreanJosa.I_GA.attachTo(null)).isNull();
    }
}
