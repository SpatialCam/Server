package com.spatialcam.server.grpc;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.SQLException;
import java.sql.SQLTransientConnectionException;

import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.jdbc.CannotGetJdbcConnectionException;
import org.springframework.jdbc.UncategorizedSQLException;

/** 분류표 단위 테스트 — Spring/DB 없이 수 ms. */
class StorageFailuresTests {

    // ---- 일시 장애 → UNAVAILABLE (엣지 재시도) ----

    @Test
    void connectionAcquisitionFailureIsTransient() {
        // DB 다운 시 Hikari 대기 타임아웃 → Spring 이 번역한 형태. Spring 분류상은 "NonTransient" 하위.
        var e = new CannotGetJdbcConnectionException("Failed to obtain JDBC Connection",
                new SQLTransientConnectionException("pool - Connection is not available, request timed out"));
        assertThat(StorageFailures.isTransient(e)).isTrue();
    }

    @Test
    void resourceFailureIsTransient() {
        assertThat(StorageFailures.isTransient(
                new DataAccessResourceFailureException("I/O error, connection reset"))).isTrue();
    }

    @Test
    void queryTimeoutIsTransient() {
        assertThat(StorageFailures.isTransient(new QueryTimeoutException("timeout"))).isTrue();
    }

    @Test
    void untranslatedConnectionSqlStateIsTransient() {
        // Spring 이 분류 못 해 Uncategorized 로 감싼 경우 → cause 의 SQLState 08006 으로 판정
        var e = new UncategorizedSQLException("insert", "insert into events ...",
                new SQLException("An I/O error occurred while sending to the backend.", "08006"));
        assertThat(StorageFailures.isTransient(e)).isTrue();
    }

    @Test
    void adminShutdownSqlStateIsTransient() {
        assertThat(StorageFailures.isTransient(
                new SQLException("terminating connection due to administrator command", "57P01"))).isTrue();
    }

    @Test
    void transientFailureWrappedInRuntimeExceptionIsTransient() {
        assertThat(StorageFailures.isTransient(
                new IllegalStateException("wrapper", new QueryTimeoutException("timeout")))).isTrue();
    }

    // ---- 그 외 → 관여 안 함 (엣지 dead-letter 보관) ----

    @Test
    void integrityViolationIsNotTransient() {
        assertThat(StorageFailures.isTransient(
                new DataIntegrityViolationException("null value in column"))).isFalse();
    }

    @Test
    void duplicateKeyIsNotTransient() {
        // ON CONFLICT 로 나올 일이 없어야 하지만, 나온다면 재시도로 해결되지 않는다
        assertThat(StorageFailures.isTransient(new DuplicateKeyException("dup"))).isFalse();
    }

    @Test
    void programmingErrorIsNotTransient() {
        assertThat(StorageFailures.isTransient(new NullPointerException("bug"))).isFalse();
    }

    @Test
    void syntaxErrorSqlStateIsNotTransient() {
        assertThat(StorageFailures.isTransient(
                new SQLException("column \"sematic_tag\" does not exist", "42703"))).isFalse();
    }

    @Test
    void selfReferencingCauseDoesNotLoop() {
        var e = new RuntimeException("loop");
        var wrapper = new RuntimeException("outer", e);
        e.initCause(wrapper);   // e → wrapper → e → ...
        assertThat(StorageFailures.isTransient(wrapper)).isFalse();
    }
}