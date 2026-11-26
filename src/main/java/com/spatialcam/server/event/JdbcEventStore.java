package com.spatialcam.server.event;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.sql.Types;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;

/**
 * Postgres 구현. INSERT … ON CONFLICT DO NOTHING 한 문장으로 멱등을 DB 가 보장한다.
 * 트랜잭션을 따로 열지 않는다: 단일 문장 + 커넥션 auto-commit 이므로 update() 가 반환하면 이미 커밋된
 * 상태 -> EventStore 계약(반환 = 커밋 완료) 충족.
 */
@Repository
public class JdbcEventStore implements EventStore {

    private static final String INSERT = """
            insert into events (event_id, camera_id, type, track_id, class_id,
                                box_x, box_y, box_w, box_h,
                                frame_width, frame_height,
                                semantic_tag, profile_id, profile_known,
                                payload, wall_time, raw)
            values (:eventId, :cameraId, :type, :trackId, :classId,
                :boxX, :boxY, :boxW, :boxH,
                :frameWidth, :frameHeight,
                :semanticTag, :profileId, :profileKnown,
                cast(:payload as jsonb), :wallTime, :raw)
            on conflict (event_id) do nothing
            """;

    private final JdbcClient jdbc;

    public JdbcEventStore(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public boolean saveIfAbsent(EventRecord e) {
        int[] box = e.box();
        int rows = jdbc.sql(INSERT)
                .param("eventId", e.eventId())
                .param("cameraId", e.cameraId())
                .param("type", e.type())
                .param("trackId", e.trackId())
                .param("classId", e.classId())
                // null 가능 파라미터는 SQL 타입을 명시 (드라이버의 null 타입 추론에 기대지 않음)
                .param("boxX", box == null ? null : box[0], Types.INTEGER)
                .param("boxY", box == null ? null : box[1], Types.INTEGER)
                .param("boxW", box == null ? null : box[2], Types.INTEGER)
                .param("boxH", box == null ? null : box[3], Types.INTEGER)
                .param("frameWidth", e.frameWidth(), Types.INTEGER)
                .param("frameHeight", e.frameHeight(), Types.INTEGER)
                .param("semanticTag", e.semanticTag(), Types.VARCHAR)
                .param("profileId", e.profileId(), Types.VARCHAR)
                .param("profileKnown", e.profileKnown())
                .param("payload", e.payloadJson(), Types.VARCHAR)
                .param("wallTime", OffsetDateTime.ofInstant(e.wallTime(), ZoneOffset.UTC),
                        Types.TIMESTAMP_WITH_TIMEZONE)
                .param("raw", e.raw(), Types.BINARY)
                .update();
        return rows == 1;
    }
}
