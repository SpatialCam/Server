package com.spatialcam.server.event;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.testcontainers.postgresql.PostgreSQLContainer;

import com.spatialcam.server.TestcontainersConfiguration;

/**
 * V9 backfill: V8 까지 쌓인 이벤트의 주체가 event_participants 로 옮겨지는가. 애플리케이션 스키마(이미 최신)와 섞이지
 * 않게 새 스키마에서 Flyway 를 V8 → (이벤트 삽입) → V9 로 직접 돌린다. 같은 Postgres 컨테이너를 쓴다.
 */
@Import(TestcontainersConfiguration.class)
@SpringBootTest(properties = "spring.grpc.server.port=0")
class EventParticipantsMigrationTests {

    @Autowired
    PostgreSQLContainer postgres;

    @Autowired
    JdbcClient jdbc;

    @Test
    void existingEventsGetTheirSubjectBackfilled() {
        String schema = "backfill_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        try {
            flyway(schema, "8").migrate();

            jdbc.sql("""
                            insert into %s.events (event_id, camera_id, type, track_id, class_id, box_x, box_y, box_w, box_h,
                                                   profile_id, profile_known, wall_time, raw)
                            values ('e-with', 'cam-1', 2, 7, 0, 10, 20, 30, 40, 'unknown-3', false,
                                    '2026-11-01T10:00:00Z', '\\x01'),
                                   ('e-bare', 'cam-2', 4, 9, 16, null, null, null, null, null, false,
                                    '2026-11-02T10:00:00Z', '\\x01')
                            """.formatted(schema)).update();

            flyway(schema, "9").migrate();

            List<Map<String, Object>> rows = jdbc.sql("""
                            select p.event_id, p.ordinal, p.role, p.camera_id, p.track_id, p.class_id,
                                   p.box_x, p.box_h, p.profile_id, p.profile_known, p.wall_time = e.wall_time as same_time
                            from %1$s.event_participants p join %1$s.events e using (event_id)
                            order by p.event_id
                            """.formatted(schema)).query().listOfRows();
            assertThat(rows).hasSize(2);
            assertThat(rows.get(0)).containsEntry("event_id", "e-bare").containsEntry("ordinal", 0)
                    .containsEntry("role", "SUBJECT").containsEntry("camera_id", "cam-2").containsEntry("class_id", 16)
                    .containsEntry("box_x", null).containsEntry("profile_id", null).containsEntry("same_time", true);
            assertThat(rows.get(1)).containsEntry("event_id", "e-with").containsEntry("role", "SUBJECT")
                    .containsEntry("camera_id", "cam-1").containsEntry("track_id", 7).containsEntry("class_id", 0)
                    .containsEntry("box_x", 10).containsEntry("box_h", 40)
                    .containsEntry("profile_id", "unknown-3").containsEntry("profile_known", false)
                    .containsEntry("same_time", true);

            // FK·인덱스는 backfill 뒤에 만들어진다 — 둘 다 있어야 한다
            jdbc.sql("delete from %s.events where event_id = 'e-with'".formatted(schema)).update();
            assertThat(jdbc.sql("select count(*) from %s.event_participants".formatted(schema))
                    .query(Integer.class).single()).isEqualTo(1);   // on delete cascade
            assertThat(jdbc.sql("""
                            select count(*) from pg_indexes
                            where schemaname = ? and indexname = 'event_participants_person_idx'
                            """).param(schema).query(Integer.class).single()).isEqualTo(1);
        } finally {
            jdbc.sql("drop schema if exists " + schema + " cascade").update();
        }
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
