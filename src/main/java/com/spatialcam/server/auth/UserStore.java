package com.spatialcam.server.auth;

import java.util.Optional;

public interface UserStore {
    Optional<UserAccount> findByUserName(String username);

    long count();

    /** @return true = 생성, false = 같은 username이 이미 있음 */
    boolean insertIfAbsent(String username, String passwordHash, String role);
}
