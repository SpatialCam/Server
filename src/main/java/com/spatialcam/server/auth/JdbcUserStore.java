package com.spatialcam.server.auth;

import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.util.Optional;

@Repository
@RequiredArgsConstructor
public class JdbcUserStore implements UserStore {

    private final JdbcClient jdbc;

    @Override
    public Optional<UserAccount> findByUserName(String username) {
        return jdbc.sql("select id, username, password_hash, role from users where username = :username")
                .param("username", username)
                .query((rs, n) -> new UserAccount(
                        rs.getLong("id"), rs.getString("username"),
                        rs.getString("password_hash"), rs.getString("role")))
                .optional();
    }

    @Override
    public long count() {
        return jdbc.sql("select count(*) from users").query(Long.class).single();
    }

    @Override
    public boolean insertIfAbsent(String username, String passwordHash, String role) {
        return jdbc.sql("""
                        insert into users (username, password_hash, role)
                        values(:username, :passwordHash, :role)
                        on conflict (username) do nothing
                        """)
                .param("username", username)
                .param("passwordHash", passwordHash)
                .param("role",role)
                .update() == 1;
    }
}
