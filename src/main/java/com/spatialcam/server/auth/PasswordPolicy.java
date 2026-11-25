package com.spatialcam.server.auth;

import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Set;

import com.spatialcam.server.common.InvalidRequestException;

/**
 * 사용자가 정하는 비밀번호의 규칙 (가입·재설정). 순수 함수 — 저장소도 Spring 도 모른다.
 *
 * <p>근거: NIST SP 800-63B-4 — 비밀번호가 유일한 인증 수단이면 최소 15자. 대문자·특수문자 같은 <b>조합 규칙은 두지 않고</b>
 * (사람들이 "Password1!" 처럼 예측 가능하게 맞출 뿐이라), 대신 아이디 포함·흔한 패턴을 거부한다.
 *
 * <ul>
 *   <li>길이 15~20 <b>글자</b>(Unicode code point). 한글 한 글자도 1자.</li>
 *   <li>상한 20자는 NIST 권고(최대 64자 이상 허용)에서 벗어난다 — 의도: bcrypt 는 입력 앞 72<b>바이트</b>만 쓴다
 *       (CVE-2025-22228 배경). 한글 20자 = UTF-8 60바이트라 다국어 비밀번호가 잘리지 않는다.
 *       4바이트 문자(이모지 등)로 20자를 채우면 80바이트가 되므로 바이트 상한도 따로 검사한다.</li>
 *   <li>아이디 포함 금지 (대소문자 무시).</li>
 *   <li>같은 짧은 단위의 반복("aaaa…", "abcabc…"), 연속 문자열("abcdef…", "0123…", 키보드 열 "qwerty…")과
 *       그 역순, 작은 금지 목록을 거부한다. 15자 이상에서는 흔한 비밀번호 목록(대부분 8~12자)이 거의 안 걸리므로
 *       목록보다 패턴 검사가 실효가 크다. 유출 비밀번호 DB(HIBP 등) 대조는 외부 의존이라 범위 밖 — 보고서의 향후 과제.</li>
 * </ul>
 * 공백·한글·기호 모두 허용한다 (문장형 비밀번호 권장).
 */
public final class PasswordPolicy {

    public static final int MIN_LENGTH = 15;
    public static final int MAX_LENGTH = 20;
    /** bcrypt 가 실제로 쓰는 입력 길이. */
    static final int MAX_BYTES = 72;
    /** 이 길이 이하 단위의 반복은 거부 ("abab…", "abcabc…", "1234 1234…"). */
    private static final int MAX_REPEAT_UNIT = 4;

    /** 연속 문자열의 원본 (역순도 검사한다). 소문자 기준. */
    private static final String[] SEQUENCES = {
            "abcdefghijklmnopqrstuvwxyz",
            "0123456789",
            "qwertyuiop",
            "asdfghjkl",
            "zxcvbnm",
            "qwertyuiopasdfghjklzxcvbnm",
            "1qaz2wsx3edc4rfv5tgb6yhn7ujm8ik9ol0p",
            "1q2w3e4r5t6y7u8i9o0p",
    };

    /** 패턴 검사로 안 잡히는 흔한 긴 비밀번호 (소문자). 의도적으로 작다 — 위 javadoc 참고. */
    private static final Set<String> BLOCKLIST = Set.of(
            "passwordpassword", "password1234567", "password12345678", "iloveyouiloveyou",
            "letmeinletmein1", "administrator123", "welcome12345678", "changemechangeme",
            "spatialcampassword", "spatialcam123456", "qwerty123456789", "123456789qwerty",
            "aaaaaaaaaaaaaaaa", "correcthorsebattery");

    private PasswordPolicy() {
    }

    /** 위반이면 {@link InvalidRequestException} (→ 400). 메시지는 화면에 그대로 보여도 되는 수준으로. */
    public static void check(String username, String password) {
        if (password == null || password.isEmpty()) {
            throw new InvalidRequestException("password is required");
        }
        int length = password.codePointCount(0, password.length());
        if (length < MIN_LENGTH || length > MAX_LENGTH) {
            throw new InvalidRequestException(
                    "password must be " + MIN_LENGTH + " to " + MAX_LENGTH + " characters");
        }
        if (password.getBytes(StandardCharsets.UTF_8).length > MAX_BYTES) {
            throw new InvalidRequestException("password is too long in bytes (emoji etc. count as 4 bytes)");
        }
        String lower = password.toLowerCase(Locale.ROOT);
        if (username != null && !username.isBlank() && lower.contains(username.toLowerCase(Locale.ROOT))) {
            throw new InvalidRequestException("password must not contain the username");
        }
        if (isShortUnitRepeated(lower) || isSequence(lower) || BLOCKLIST.contains(lower)) {
            throw new InvalidRequestException("password is too easy to guess");
        }
    }

    /** "aaaa…", "abab…", "abcabc…" — 길이 ≤ MAX_REPEAT_UNIT 인 단위를 이어 붙인 것(끝이 잘려도 포함). */
    static boolean isShortUnitRepeated(String s) {
        for (int unit = 1; unit <= MAX_REPEAT_UNIT; unit++) {
            boolean repeated = true;
            for (int i = unit; i < s.length(); i++) {
                if (s.charAt(i) != s.charAt(i - unit)) {
                    repeated = false;
                    break;
                }
            }
            if (repeated) {
                return true;
            }
        }
        return false;
    }

    /** 연속 문자열의 일부(한 바퀴 넘게 이어져도 포함)이거나 그 역순. */
    static boolean isSequence(String s) {
        for (String seq : SEQUENCES) {
            String cycled = seq.repeat(3);   // 20자 비밀번호가 원본 길이를 넘어 감아 돌아도 잡히게
            String reversed = new StringBuilder(cycled).reverse().toString();
            if (cycled.contains(s) || reversed.contains(s)) {
                return true;
            }
        }
        return false;
    }
}
