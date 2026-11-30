package com.spatialcam.server.search;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.postgresql.PostgreSQLContainer;

import com.spatialcam.server.TestcontainersConfiguration;
import com.spatialcam.server.search.EventIndexStore.Task;

/**
 * 인덱싱 장부의 의미: 무엇이 "할 일" 로 나오는가(due), 성공·실패 기록이 그것을 어떻게 바꾸는가.
 * due 는 카메라 범위가 없는 전역 질의라 다른 테스트의 이벤트와 섞이지 않게 <b>테스트마다 새 스키마</b>(최신까지 migrate)에서
 * store 를 직접 만든다. 컨테이너는 Spring 테스트 컨텍스트의 것을 같이 쓴다.
 */
@Import(TestcontainersConfiguration.class)
@SpringBootTest(properties = "spring.grpc.server.port=0")
class EventIndexStoreTests {

    private static final Instant T0 = Instant.parse("2026-11-20T12:00:00Z");

    @Autowired
    PostgreSQLContainer postgres;

    String schema;
    JdbcClient db;
    JdbcEventIndexStore store;

    @BeforeEach
    void freshSchema() {
        schema = "evidx_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        Flyway.configure()
                .dataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())
                .schemas(schema)
                .locations("classpath:db/migration")
                .load()
                .migrate();
        DriverManagerDataSource ds = new DriverManagerDataSource(postgres.getJdbcUrl(), postgres.getUsername(),
                postgres.getPassword());
        ds.setSchema(schema);
        db = JdbcClient.create(ds);
        store = new JdbcEventIndexStore(db);
    }

    @AfterEach
    void dropSchema() {
        db.sql("drop schema if exists " + schema + " cascade").update();
    }

    @Test
    void indexableEventsWithoutARowAreDueNewestFirst() {
        event("e-loiter", 1, T0.minusSeconds(30));
        event("e-fall", 2, T0.minusSeconds(10));
        event("e-transit", 3, T0.minusSeconds(20));
        event("e-unknown", 4, T0.minusSeconds(5));     // UNKNOWN_DETECTED — 렌더링 대상 아님
        event("e-future-type", 9, T0.minusSeconds(1)); // 서버가 모르는 종류

        List<Task> due = store.due(T0, 10);

        assertThat(due).extracting(Task::eventId).containsExactly("e-fall", "e-transit", "e-loiter");
        Task fall = due.get(0);
        assertThat(fall.cameraId()).isEqualTo("cam-1");
        assertThat(fall.type()).isEqualTo(2);
        assertThat(fall.wallTime()).isEqualTo(T0.minusSeconds(10));
        assertThat(fall.needsText()).isTrue();
        assertThat(fall.needsImage()).isFalse();        // 클립 없음
        assertThat(fall.pointExists()).isFalse();
        assertThat(fall.textHash()).isNull();
        assertThat(fall.attempts()).isZero();
        assertThat(count()).isZero();                   // due 는 읽기만 한다

        assertThat(store.due(T0, 2)).extracting(Task::eventId).containsExactly("e-fall", "e-transit");
    }

    @Test
    void keyframeAddsImageWorkWhicheverArrivesFirst() {
        clip("e-clip-first", "keyframes/e-clip-first.jpg");   // 클립이 메타보다 먼저 (clips 에는 FK 없음)
        event("e-clip-first", 2, T0.minusSeconds(10));
        event("e-no-keyframe", 2, T0.minusSeconds(20));
        clip("e-no-keyframe", null);

        List<Task> due = store.due(T0, 10);

        assertThat(due).extracting(Task::eventId).containsExactly("e-clip-first", "e-no-keyframe");
        assertThat(due.get(0).needsImage()).isTrue();
        assertThat(due.get(0).keyframeKey()).isEqualTo("keyframes/e-clip-first.jpg");
        assertThat(due.get(1).needsImage()).isFalse();
        assertThat(due.get(1).keyframeKey()).isNull();
    }

    @Test
    void textThenImageClearsTheWorkAndRecordsWhatWasIndexed() {
        event("e-1", 2, T0.minusSeconds(10));
        clip("e-1", "keyframes/e-1.jpg");

        assertThat(store.markTextIndexed("e-1", "hash-1", 4, "e5-small", T0)).isTrue();

        Task left = store.due(T0, 10).get(0);
        assertThat(left.needsText()).isFalse();
        assertThat(left.needsImage()).isTrue();
        assertThat(left.pointExists()).isTrue();        // 이후 쓰기는 update_vectors
        assertThat(left.textHash()).isEqualTo("hash-1");

        assertThat(store.markImageIndexed("e-1", "clip-ko", T0.plusSeconds(1))).isTrue();
        assertThat(store.due(T0.plusSeconds(1), 10)).isEmpty();

        Map<String, Object> row = row("e-1");
        assertThat(row).containsEntry("text_hash", "hash-1").containsEntry("text_profile_version", 4L)
                .containsEntry("text_model", "e5-small").containsEntry("image_model", "clip-ko")
                .containsEntry("attempts", 0).containsEntry("next_attempt_at", null).containsEntry("last_error", null);
        assertThat(row.get("text_indexed_at")).isNotNull();
        assertThat(row.get("image_indexed_at")).isNotNull();
    }

    @Test
    void imageBeforeTextKeepsTheTextWorkAndThePointUncreated() {
        event("e-1", 2, T0.minusSeconds(10));
        clip("e-1", "keyframes/e-1.jpg");

        store.markImageIndexed("e-1", "clip-ko", T0);

        Task left = store.due(T0, 10).get(0);
        assertThat(left.needsText()).isTrue();
        assertThat(left.needsImage()).isFalse();
        assertThat(left.pointExists()).isFalse();       // 포인트 존재 판단은 text_hash 로만
    }

    @Test
    void failuresBackOffCountAndClearOnSuccess() {
        event("e-1", 2, T0.minusSeconds(10));
        Instant retry = T0.plus(Duration.ofSeconds(30));

        assertThat(store.recordFailure("e-1", "embedding 503", retry)).isTrue();   // 행이 없어도 만든다

        assertThat(store.due(T0, 10)).isEmpty();                                   // backoff 중
        assertThat(store.due(retry.minusMillis(1), 10)).isEmpty();
        Task again = store.due(retry, 10).get(0);                                  // 경계 포함
        assertThat(again.attempts()).isEqualTo(1);
        assertThat(again.needsText()).isTrue();

        store.recordFailure("e-1", "qdrant timeout", retry.plusSeconds(60));
        assertThat(row("e-1")).containsEntry("attempts", 2).containsEntry("last_error", "qdrant timeout");

        store.markTextIndexed("e-1", "hash-1", 0, "e5-small", retry.plusSeconds(60));
        assertThat(row("e-1")).containsEntry("attempts", 0).containsEntry("next_attempt_at", null)
                .containsEntry("last_error", null);
    }

    @Test
    void failureAfterSuccessKeepsTheIndexedState() {
        event("e-1", 2, T0.minusSeconds(10));
        clip("e-1", "keyframes/e-1.jpg");
        store.markTextIndexed("e-1", "hash-1", 0, "e5-small", T0);

        store.recordFailure("e-1", "image decode", T0.plusSeconds(30));            // 이미지 작업 실패

        Task left = store.due(T0.plusSeconds(30), 10).get(0);
        assertThat(left.needsText()).isFalse();
        assertThat(left.pointExists()).isTrue();
        assertThat(left.textHash()).isEqualTo("hash-1");
        assertThat(left.attempts()).isEqualTo(1);
    }

    @Test
    void markingTheSameResultTwiceKeepsOneRow() {
        event("e-1", 2, T0.minusSeconds(10));

        store.markTextIndexed("e-1", "hash-1", 0, "e5-small", T0);
        store.markTextIndexed("e-1", "hash-1", 0, "e5-small", T0);

        assertThat(count()).isEqualTo(1);
        assertThat(store.due(T0, 10)).isEmpty();
    }

    @Test
    void writesForAVanishedEventAreNoOps() {
        assertThat(store.markTextIndexed("gone", "h", 0, "m", T0)).isFalse();
        assertThat(store.markImageIndexed("gone", "m", T0)).isFalse();
        assertThat(store.recordFailure("gone", "x", T0)).isFalse();
        assertThat(count()).isZero();
    }

    @Test
    void longErrorsAreTruncated() {
        event("e-1", 2, T0.minusSeconds(10));

        store.recordFailure("e-1", "x".repeat(5000), T0);

        assertThat((String) row("e-1").get("last_error")).hasSize(JdbcEventIndexStore.MAX_ERROR_LENGTH);
    }

    private void event(String id, int type, Instant wallTime) {
        db.sql("""
                        insert into events (event_id, camera_id, type, track_id, class_id, wall_time, raw)
                        values (:id, 'cam-1', :type, 1, 0, :wall, '\\x01')
                        """)
                .param("id", id)
                .param("type", type)
                .param("wall", java.time.OffsetDateTime.ofInstant(wallTime, java.time.ZoneOffset.UTC))
                .update();
    }

    private void clip(String eventId, String keyframeKey) {
        db.sql("""
                        insert into clips (event_id, camera_id, object_key, content_type, size_bytes, keyframe_key)
                        values (:id, 'cam-1', :key, 'video/mp4', 1, :keyframe)
                        """)
                .param("id", eventId)
                .param("key", "clips/" + eventId + ".mp4")
                .param("keyframe", keyframeKey, java.sql.Types.VARCHAR)
                .update();
    }

    private Map<String, Object> row(String eventId) {
        return db.sql("select * from event_index where event_id = :id").param("id", eventId).query().singleRow();
    }

    private int count() {
        return db.sql("select count(*) from event_index").query(Integer.class).single();
    }
}
