package com.spatialcam.server.search;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.UUID;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.testcontainers.postgresql.PostgreSQLContainer;

import com.spatialcam.server.TestcontainersConfiguration;

/**
 * V10 event_index: 기존 이벤트를 채우지 않는다(sweep 이 행 없는 이벤트를 찾는다), 이벤트 삭제를 따라간다, "인덱싱됨" 이면
 * 무엇으로 인덱싱했는지가 반드시 남는다. EventParticipantsMigrationTests 와 같이 새 스키마에서 V9 → (이벤트) → V10 을 직접 돌린다.
 */
@Import(TestcontainersConfiguration.class)
@SpringBootTest(properties = "spring.grpc.server.port=0")
class EventIndexMigrationTests {

    @Autowired
    PostgreSQLContainer postgres;

    @Autowired
    JdbcClient jdbc;

    @Test
    void existingEventsAreNotBackfilledAndRowsFollowTheirEvent() {
        String schema = "evidx_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        try {
            flyway(schema, "9").migrate();
            jdbc.sql("""
                            insert into %s.events (event_id, camera_id, type, track_id, class_id, wall_time, raw)
                            values ('e-old', 'cam-1', 2, 7, 0, '2026-11-01T10:00:00Z', '\\x01'),
                                   ('e-other', 'cam-1', 1, 8, 0, '2026-11-01T11:00:00Z', '\\x01')
                            """.formatted(schema)).update();

            flyway(schema, "10").migrate();

            // backfill 없음 — V9 까지의 이벤트는 장부에 행이 없고, 워커의 sweep(left join)이 찾는다
            assertThat(count(schema)).isZero();

            jdbc.sql("""
                            insert into %s.event_index (event_id, text_hash, text_profile_version, text_model, text_indexed_at)
                            values ('e-old', 'h', 0, 'm', now()), ('e-other', null, null, null, null)
                            """.formatted(schema)).update();
            assertThat(jdbc.sql("""
                            select attempts = 0 and text_generation = 0 from %s.event_index where event_id = 'e-other'
                            """.formatted(schema)).query(Boolean.class).single()).isTrue();   // 기본값 0
            // FK 이름은 V9(event_participants_event_fk)와 같은 규칙으로 명시
            assertThat(jdbc.sql("""
                            select count(*) from pg_constraint c join pg_namespace n on n.oid = c.connamespace
                            where n.nspname = ? and c.conname = 'event_index_event_fk' and c.contype = 'f'
                            """).param(schema).query(Integer.class).single()).isEqualTo(1);

            // 이벤트를 지우면 장부 행도 (on delete cascade)
            jdbc.sql("delete from %s.events where event_id = 'e-old'".formatted(schema)).update();
            assertThat(count(schema)).isEqualTo(1);

            // 없는 이벤트의 행은 만들 수 없다 (FK)
            assertThatThrownBy(() -> jdbc.sql("insert into %s.event_index (event_id) values ('nope')".formatted(schema))
                    .update()).isInstanceOf(DataIntegrityViolationException.class);
        } finally {
            jdbc.sql("drop schema if exists " + schema + " cascade").update();
        }
    }

    @Test
    void indexedStateMustRecordWhatItWasIndexedWith() {
        String schema = "evidx_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        try {
            flyway(schema, "10").migrate();
            jdbc.sql("""
                            insert into %s.events (event_id, camera_id, type, track_id, class_id, wall_time, raw)
                            values ('e-1', 'cam-1', 2, 7, 0, '2026-11-01T10:00:00Z', '\\x01')
                            """.formatted(schema)).update();

            // text 인덱싱됨인데 hash / version / model 중 하나라도 없으면 거부
            for (String values : new String[] {"null, 0, 'm'", "'h', null, 'm'", "'h', 0, null"}) {
                assertThatThrownBy(() -> jdbc.sql("""
                                insert into %s.event_index (event_id, text_hash, text_profile_version, text_model, text_indexed_at)
                                values ('e-1', %s, now())
                                """.formatted(schema, values)).update())
                        .as(values).isInstanceOf(DataIntegrityViolationException.class);
            }
            // image 인덱싱됨인데 모델 없음 → 거부
            assertThatThrownBy(() -> jdbc.sql("""
                            insert into %s.event_index (event_id, image_indexed_at) values ('e-1', now())
                            """.formatted(schema)).update()).isInstanceOf(DataIntegrityViolationException.class);
            // 음수 attempts / 음수 세대 → 거부
            assertThatThrownBy(() -> jdbc.sql("""
                            insert into %s.event_index (event_id, attempts) values ('e-1', -1)
                            """.formatted(schema)).update()).isInstanceOf(DataIntegrityViolationException.class);
            assertThatThrownBy(() -> jdbc.sql("""
                            insert into %s.event_index (event_id, text_generation) values ('e-1', -1)
                            """.formatted(schema)).update()).isInstanceOf(DataIntegrityViolationException.class);

            // hash 만 있고 indexed_at 이 null = "포인트는 있고 다시 써야 함"(태그 수정 후) — 허용
            jdbc.sql("""
                            insert into %s.event_index (event_id, text_hash, text_profile_version, text_model)
                            values ('e-1', 'h', 3, 'm')
                            """.formatted(schema)).update();
            assertThat(count(schema)).isEqualTo(1);
        } finally {
            jdbc.sql("drop schema if exists " + schema + " cascade").update();
        }
    }

    private int count(String schema) {
        return jdbc.sql("select count(*) from %s.event_index".formatted(schema)).query(Integer.class).single();
    }

    private Flyway flyway(String schema, String target) {
        return Flyway.configure()
                .dataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())
                .schemas(schema)
                .locations("classpath:db/migration")
                .target(target)
                .load();
    }
}
