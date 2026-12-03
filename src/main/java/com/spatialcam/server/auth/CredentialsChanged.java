package com.spatialcam.server.auth;

/**
 * 비밀번호가 바뀌었다(로그인한 사용자의 변경 또는 재설정). 그 전에 발급된 로그인 토큰은 이미 무효다
 * ({@link CredentialsNotChangedValidator}) — 이 이벤트는 토큰을 다시 검사하지 않는 오래 열린 연결(SSE)을 닫게 한다.
 * auth 가 stream 을 모르게 이벤트로 넘긴다. 트랜잭션 밖에서 발행된다(저장은 조건부 UPDATE 한 문장).
 *
 * @param userId users.id
 */
public record CredentialsChanged(long userId) {
}
