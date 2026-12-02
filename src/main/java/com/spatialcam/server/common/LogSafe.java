package com.spatialcam.server.common;

/**
 * 사용자가 보낸 값(형식 검사 전의 식별자 — 예: 비밀번호 찾기의 cameraId)을 로그에 넣을 때. 제어 문자·서식 문자(줄바꿈, ANSI escape,
 * 보이지 않는 글자)를 '?' 로 바꿔 로그 줄 위조를 막고, {@value #MAX_CHARS}자에서 잘라 긴 입력으로 로그를 채우지 못하게 한다.
 * 비밀값이 섞일 수 있는 칸(로그인 아이디 — 비밀번호를 잘못 친 경우)은 이것으로도 남기지 않는다.
 */
public final class LogSafe {

    static final int MAX_CHARS = 64;

    private LogSafe() {
    }

    public static String value(String raw) {
        if (raw == null) {
            return "";
        }
        StringBuilder out = new StringBuilder(Math.min(raw.length(), MAX_CHARS + 1));
        int count = 0;
        for (int i = 0; i < raw.length(); ) {
            int cp = raw.codePointAt(i);
            i += Character.charCount(cp);
            if (count == MAX_CHARS) {
                out.append('…');
                break;
            }
            int type = Character.getType(cp);
            boolean unsafe = Character.isISOControl(cp) || type == Character.FORMAT
                    || type == Character.LINE_SEPARATOR || type == Character.PARAGRAPH_SEPARATOR;
            out.appendCodePoint(unsafe ? '?' : cp);
            count++;
        }
        return out.toString();
    }
}
