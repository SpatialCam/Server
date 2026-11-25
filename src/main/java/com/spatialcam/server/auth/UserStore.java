package com.spatialcam.server.auth;

import java.time.Instant;
import java.util.Optional;

public interface UserStore {
    Optional<UserAccount> findByUserName(String username);

    long count();

    /** @return true = 생성, false = 같은 username 이 이미 있음 (대소문자 구분) */
    boolean insertIfAbsent(NewUser user);

    /** 비밀번호가 마지막으로 바뀐 시각. 사용자가 없으면 empty. 토큰 폐기 확인용 — 요청마다 불리므로 username unique 인덱스 조회 한 번. */
    Optional<Instant> credentialsChangedAt(String username);

    /**
     * 비밀번호 교체 + 변경 시각 갱신. 현재 해시가 {@code expectedHash} 일 때만 바꾼다 (비교 후 교체를 한 문장으로) —
     * 같은 재설정 토큰으로 동시에 두 번 요청해도 한 번만 성공한다.
     *
     * @return true = 바뀜, false = 그 사이 이미 바뀌었거나 사용자 없음
     */
    boolean updatePasswordIfUnchanged(String username, String expectedHash, String newHash, Instant changedAt);
}
