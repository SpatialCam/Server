package com.spatialcam.server.auth;

import java.sql.Types;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Optional;

import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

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
    public boolean insertIfAbsent(NewUser user) {
        return jdbc.sql("""
                        insert into users (username, password_hash, role, privacy_consented_at, credentials_changed_at)
                        values (:username, :passwordHash, :role, :consentedAt, :credentialsChangedAt)
                        on conflict (username) do nothing
                        """)
                .param("username", user.username())
                .param("passwordHash", user.passwordHash())
                .param("role", user.role())
                .param("consentedAt", utc(user.privacyConsentedAt()), Types.TIMESTAMP_WITH_TIMEZONE)
                .param("credentialsChangedAt", utc(user.credentialsChangedAt()), Types.TIMESTAMP_WITH_TIMEZONE)
                .update() == 1;
    }

    @Override
    public Optional<Instant> credentialsChangedAt(String username) {
        return jdbc.sql("select credentials_changed_at from users where username = :username")
                .param("username", username)
                .query((rs, n) -> rs.getObject("credentials_changed_at", OffsetDateTime.class).toInstant())
                .optional();
    }

    @Override
    public boolean updatePasswordIfUnchanged(String username, String expectedHash, String newHash, Instant changedAt) {
        return jdbc.sql("""
                        update users set password_hash = :newHash, credentials_changed_at = :changedAt
                        where username = :username and password_hash = :expectedHash
                        """)
                .param("newHash", newHash)
                .param("changedAt", utc(changedAt), Types.TIMESTAMP_WITH_TIMEZONE)
                .param("username", username)
                .param("expectedHash", expectedHash)
                .update() == 1;
    }

    private static OffsetDateTime utc(Instant instant) {
        return instant == null ? null : OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
    }
}
