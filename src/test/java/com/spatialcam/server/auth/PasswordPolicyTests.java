package com.spatialcam.server.auth;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.spatialcam.server.common.InvalidRequestException;

/** 비밀번호 정책 단위 테스트 — 경계값과 패턴. Spring 없이 돈다. */
class PasswordPolicyTests {

    private static final String USER = "alice";

    @Test
    void lengthIsCountedInCharactersNotBytes() {
        accepted("lime-river-ston");                          // 15자 (하한)
        accepted("blue-river-stone-42");                      // 19자
        accepted("가나다라마바사아자차카타파하가나다라마바");      // 한글 20자 = 60바이트 (상한)
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "blue-river-sto",               // 14자
            "blue-river-stone-42-xy",       // 22자
            "가나다라마바사아자차카타파하가나다라마바사"   // 한글 21자
    })
    void lengthBounds(String password) {
        rejected(password);
    }

    @Test
    void fourByteCharactersAreCappedAt72Bytes() {
        String face = "😀";                          // 😀 = UTF-8 4바이트, 1자
        accepted(face.repeat(17) + "x");                       // 18자, 69바이트 — 반복 검사에 안 걸리게 끝을 바꿈
        rejected(face.repeat(19) + "x");                       // 20자(길이는 통과), 77바이트 → 거부
    }

    @Test
    void passwordContainingUsernameIsRejectedIgnoringCase() {
        rejected("my-ALICE-password!");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "aaaaaaaaaaaaaaaa",            // 한 글자 반복
            "abababababababab",            // 2자 단위
            "abcabcabcabcabca",            // 3자 단위, 끝이 잘림
            "1234123412341234",            // 4자 단위
            "abcdefghijklmnopq",           // 알파벳 연속
            "zyxwvutsrqponmlkj",           // 역순
            "7890123456789012",            // 숫자 연속, 한 바퀴 넘게
            "qwertyuiopasdfgh",            // 키보드 열
            "1q2w3e4r5t6y7u8i",            // 키보드 지그재그
            "PasswordPassword"             // 금지 목록 (대소문자 무시)
    })
    void guessablePatternsAreRejected(String password) {
        rejected(password);
    }

    @Test
    void ordinaryPassphrasesAreAccepted() {
        accepted("correct horse 42!");
        accepted("산책하는 고양이 세 마리 봄");                 // 15자
        accepted("Tr0ub4dor&3-river");
    }

    @Test
    void missingPasswordIsRejected() {
        rejected(null);
        rejected("");
    }

    private static void accepted(String password) {
        assertThatCode(() -> PasswordPolicy.check(USER, password)).as(password).doesNotThrowAnyException();
    }

    private static void rejected(String password) {
        assertThatThrownBy(() -> PasswordPolicy.check(USER, password)).as(String.valueOf(password))
                .isInstanceOf(InvalidRequestException.class);
    }
}
