package com.spatialcam.server.unknown;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Types;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;

import org.springframework.jdbc.core.SqlParameterValue;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.core.support.AbstractSqlTypeValue;
import org.springframework.stereotype.Repository;

import lombok.RequiredArgsConstructor;

@Repository
@RequiredArgsConstructor
public class JdbcUnknownStore implements UnknownStore {

    /** EventType.EVENT_TYPE_UNKNOWN_DETECTED 의 wire 값 (events.type 은 숫자로 저장). */
    static final int UNKNOWN_DETECTED_TYPE = 4;

    private final JdbcClient jdbc;

    /**
     * 다른 카메라가 남의 event_id 로 감지를 보내는 경우는 수신 경로가 먼저 거부한다(EdgeEventGrpcService). 그래도 남은 불일치 행은
     * events.raw 를 읽고 고치는 쪽이 카메라를 맞춰 막는다({@link #loadRawEvent}, JdbcProfileStore.rawEvent/replaceRaw).
     */
    @Override
    public boolean insertIfAbsent(UnknownDetection d) {
        int rows = jdbc.sql("""
                        insert into unknowns (event_id, camera_id, local_id, detected_at,
                                              embedding, best_score, best_profile_id)
                        values (:eventId, :cameraId, :localId, :detectedAt,
                                :embedding, :bestScore, :bestProfileId)
                        on conflict (event_id) do nothing
                        """)
                .param("eventId", d.eventId())
                .param("cameraId", d.cameraId())
                .param("localId", d.localId())
                .param("detectedAt", OffsetDateTime.ofInstant(d.detectedAt(), ZoneOffset.UTC),
                        Types.TIMESTAMP_WITH_TIMEZONE)
                .param("embedding", realArray(d.embedding()))
                .param("bestScore", d.bestScore())
                .param("bestProfileId", d.bestProfileId(), Types.VARCHAR)
                .update();
        return rows == 1;
    }

    /**
     * float[] → Postgres real[] (float4[]).
     *
     * <p>primitive 배열을 그대로 넘기는 방식은 드라이버 확장 기능이라 Spring 바인딩 경로에서 거부된다.
     * JDBC 표준 {@link Connection#createArrayOf} 로 java.sql.Array 를 만들어 넘긴다 — 바인딩 시점의
     * 커넥션으로 만들어야 하므로 {@link AbstractSqlTypeValue} 콜백을 쓴다. 비었으면 SQL NULL.
     */
    private static SqlParameterValue realArray(float[] values) {
        if (values.length == 0) {
            return new SqlParameterValue(Types.ARRAY, null);
        }
        Float[] boxed = new Float[values.length];
        for (int i = 0; i < values.length; i++) {
            boxed[i] = values[i];
        }
        return new SqlParameterValue(Types.ARRAY, new AbstractSqlTypeValue() {
            @Override
            protected Object createTypeValue(Connection con, int sqlType, String typeName) throws SQLException {
                return con.createArrayOf("float4", boxed);
            }
        });
    }

    @Override
    public List<String> findPendingSnapshots(int limit) {
        return jdbc.sql("""
                        select event_id from unknowns
                        where snapshot_status = 'pending'
                        order by received_at
                        limit :limit
                        """)
                .param("limit", limit)
                .query(String.class)
                .list();
    }

    @Override
    public Optional<byte[]> loadRawEvent(String eventId) {
        // 그 감지 행과 같은 카메라의 이벤트만(심층 방어 — insertIfAbsent 와 같은 조건)
        return jdbc.sql("""
                        select e.raw from events e
                        join unknowns u on u.event_id = e.event_id and u.camera_id = e.camera_id
                        where e.event_id = :eventId
                        """)
                .param("eventId", eventId)
                .query(byte[].class)
                .optional();
    }

    @Override
    public boolean markSnapshotStored(String eventId, String objectKey) {
        return jdbc.sql("""
                        update unknowns set snapshot_status = 'stored', snapshot_key = :key
                        where event_id = :eventId and snapshot_status = 'pending'
                        """)
                .param("key", objectKey)
                .param("eventId", eventId)
                .update() == 1;
    }

    @Override
    public void markSnapshotAbsent(String eventId) {
        jdbc.sql("update unknowns set snapshot_status = 'absent' where event_id = :eventId and snapshot_status = 'pending'")
                .param("eventId", eventId)
                .update();
    }

    @Override
    public void keepSnapshotForPurge(String eventId, String objectKey) {
        jdbc.sql("""
                        update unknowns set snapshot_key = :key
                        where event_id = :eventId and snapshot_status = 'deleted' and snapshot_key is null
                        """)
                .param("key", objectKey)
                .param("eventId", eventId)
                .update();
    }

    @Override
    public List<byte[]> findUnindexedUnknownEvents(int limit) {
        return jdbc.sql("""
                        select e.raw from events e
                        where e.type = :type
                          and not exists (select 1 from unknowns u where u.event_id = e.event_id)
                        order by e.wall_time
                        limit :limit
                        """)
                .param("type", UNKNOWN_DETECTED_TYPE)
                .param("limit", limit)
                .query(byte[].class)
                .list();
    }
}