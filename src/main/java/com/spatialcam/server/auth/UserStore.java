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
}
