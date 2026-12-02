package com.spatialcam.server.common;

/**
 * 형식 검사 없이 들어오는 식별자(로그인 아이디, 비밀번호 찾기·카메라 등록의 cameraId)를 DB 조회에 넣어도 되는지.
 *
 * <p>Postgres text 는 NUL(U+0000)을 받지 않아 조회가 예외(→ 500)로 끝나고, 실패 시도 카운터도 세지 못한다. 그런 값과 다른 제어
 * 문자가 든 값은 어떤 계정·카메라와도 일치할 수 없으므로(가입 아이디·발급 cameraId 형식에 없음) 조회하지 않고 "없음" 으로 다룬다 —
 * 응답·시간·카운트가 없는 계정과 같다.
 */
public final class Identifiers {

    private Identifiers() {
    }

    /** null 이 아니고 비어 있지 않으며 제어 문자가 없다. */
    public static boolean lookupSafe(String id) {
        if (id == null || id.isBlank()) {
            return false;
        }
        for (int i = 0; i < id.length(); i++) {
            if (Character.isISOControl(id.charAt(i))) {
                return false;
            }
        }
        return true;
    }
}
