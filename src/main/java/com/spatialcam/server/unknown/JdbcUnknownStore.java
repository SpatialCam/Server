package com.spatialcam.server.unknown;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;

import org.springframework.jdbc.core.SqlParameterValue;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.core.support.AbstractSqlTypeValue;
import org.springframework.stereotype.Repository;

import com.spatialcam.server.profile.DetectionEraser;
import com.spatialcam.server.profile.LocalIdResolution;

import lombok.RequiredArgsConstructor;

@Repository
@RequiredArgsConstructor
public class JdbcUnknownStore implements UnknownStore {

    /** EventType.EVENT_TYPE_UNKNOWN_DETECTED 의 wire 값 (events.type 은 숫자로 저장). */
    static final int UNKNOWN_DETECTED_TYPE = 4;

    private final JdbcClient jdbc;

    /**
     * 지운 사람 판정(사용자 결정 12-03): 같은 camera·local_id 의 최신 감지(감지 시각 + 여유 이전, {@link LocalIdResolution#latestDetection})
     * 가 삭제된 프로필에 묶였으면 그 프로필. 엣지는 같은 사람에게 같은 unknown-N 을 계속 붙이므로, 사람을 지운 뒤 늦게 도착한 감지도
     * 그 사람이다 — 번호가 재사용된 뒤(더 늦은 미할당 감지가 있음)의 감지는 이 규칙에서 빠진다.
     */
    private static final String ERASED_PROFILE = """
            select p.profile_id from (%s) ld
            join profiles p on p.profile_id = ld.profile_id and p.deleted
            """.formatted(LocalIdResolution.latestDetection("cast(:cameraId as text)", "cast(:localId as text)",
                    "cast(:detectedAt as timestamptz)"));

    /**
     * 한 문장: 판정(gone) + 삽입. 지운 사람이면 삭제된 프로필에 묶고 embedding 없이 'deleted' — V12(프로필 삭제 = 얼굴 데이터 삭제)가
     * 남기는 모양과 같다(사진 업로드 대상이 아니고, 피드의 NOT_AN_ERASED_PERSON·후보 목록에서 빠진다). returning 이 비면 재전송.
     * 다른 카메라가 남의 event_id 로 감지를 보내는 경우는 수신 경로가 먼저 거부하고(EdgeEventGrpcService), 남은 불일치 행은 events.raw 를
     * 읽고 고치는 쪽이 카메라를 맞춰 막는다({@link #loadRawEvent}, JdbcProfileStore.rawEvent/replaceRaw).
     */
    private static final String RECORD = """
            with gone as (%s)
            insert into unknowns (event_id, camera_id, local_id, detected_at,
                                  embedding, best_score, best_profile_id, profile_id, snapshot_status)
            select :eventId, :cameraId, :localId, :detectedAt,
                   case when g.profile_id is null then cast(:embedding as real[]) end,
                   :bestScore, :bestProfileId, g.profile_id,
                   case when g.profile_id is null then 'pending' else 'deleted' end
            from (select 1) one
            left join gone g on true
            on conflict (event_id) do nothing
            returning snapshot_status
            """.formatted(ERASED_PROFILE);

    @Override
    public Recorded record(UnknownDetection d) {
        return jdbc.sql(RECORD)
                .param("eventId", d.eventId())
                .param("cameraId", d.cameraId())
                .param("localId", d.localId())
                .param("detectedAt", OffsetDateTime.ofInstant(d.detectedAt(), ZoneOffset.UTC),
                        Types.TIMESTAMP_WITH_TIMEZONE)
                .param("embedding", realArray(d.embedding()))
                .param("bestScore", d.bestScore())
                .param("bestProfileId", d.bestProfileId(), Types.VARCHAR)
                .query(String.class)
                .optional()
                .map(status -> "deleted".equals(status) ? Recorded.ERASED : Recorded.NEW)
                .orElse(Recorded.DUPLICATE);
    }

    @Override
    public Optional<String> erasedProfileFor(String cameraId, String localId, Instant detectedAt) {
        return jdbc.sql(ERASED_PROFILE)
                .param("cameraId", cameraId)
                .param("localId", localId)
                .param("detectedAt", OffsetDateTime.ofInstant(detectedAt, ZoneOffset.UTC), Types.TIMESTAMP_WITH_TIMEZONE)
                .query(String.class)
                .optional();
    }

    @Override
    public void scrubRaw(String eventId) {
        loadRawEvent(eventId).ifPresent(raw -> {
            byte[] scrubbed = DetectionEraser.scrub(eventId, raw);
            if (scrubbed != raw) {
                jdbc.sql("""
                                update events e set raw = :raw
                                where e.event_id = :eventId
                                  and exists (select 1 from unknowns u
                                              where u.event_id = e.event_id and u.camera_id = e.camera_id)
                                """)
                        .param("raw", scrubbed)
                        .param("eventId", eventId)
                        .update();
            }
        });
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
    public Optional<String> snapshotStatus(String eventId) {
        return jdbc.sql("select snapshot_status from unknowns where event_id = :eventId")
                .param("eventId", eventId)
                .query(String.class)
                .optional();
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