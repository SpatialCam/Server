package com.spatialcam.server.clip;

import java.sql.Types;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import lombok.RequiredArgsConstructor;

/**
 * Postgres 구현. INSERT … ON CONFLICT DO UPDATE 한 문장 (auto-commit → 반환 = 커밋 완료).
 */
@Repository
@RequiredArgsConstructor
public class JdbcClipStore implements ClipStore {

    // RETURNING (xmax = 0): PostgreSQL 에서 이 문장이 새 행을 넣었으면 true, 기존 행을 갱신했으면 false.
    // (갱신된 행은 xmax 에 이 트랜잭션 id 가 기록된다) — 로그에서 최초 수신/재전송 구분용.
    private static final String UPSERT = """
            insert into clips (event_id, camera_id, object_key, content_type, size_bytes,
                               start_time, end_time, event_time,
                               width, height, fps, truncated, keyframe_key)
            values (:eventId, :cameraId, :objectKey, :contentType, :sizeBytes,
                    :startTime, :endTime, :eventTime,
                    :width, :height, :fps, :truncated, :keyframeKey)
            on conflict (event_id) do update set
                camera_id    = excluded.camera_id,
                object_key   = excluded.object_key,
                content_type = excluded.content_type,
                size_bytes   = excluded.size_bytes,
                start_time   = excluded.start_time,
                end_time     = excluded.end_time,
                event_time   = excluded.event_time,
                width        = excluded.width,
                height       = excluded.height,
                fps          = excluded.fps,
                truncated    = excluded.truncated,
                keyframe_key = coalesce(excluded.keyframe_key, clips.keyframe_key),
                updated_at   = now()
            returning (xmax = 0) as inserted
            """;

    private final JdbcClient jdbc;

    @Override
    public boolean upsert(ClipRecord c) {
        return jdbc.sql(UPSERT)
                .param("eventId", c.eventId())
                .param("cameraId", c.cameraId())
                .param("objectKey", c.objectKey())
                .param("contentType", c.contentType())
                .param("sizeBytes", c.sizeBytes())
                .param("startTime", toTimestamp(c.startTime()), Types.TIMESTAMP_WITH_TIMEZONE)
                .param("endTime", toTimestamp(c.endTime()), Types.TIMESTAMP_WITH_TIMEZONE)
                .param("eventTime", toTimestamp(c.eventTime()), Types.TIMESTAMP_WITH_TIMEZONE)
                .param("width", c.width(), Types.INTEGER)
                .param("height", c.height(), Types.INTEGER)
                .param("fps", c.fps(), Types.INTEGER)
                .param("truncated", c.truncated())
                .param("keyframeKey", c.keyframeKey(), Types.VARCHAR)
                .query(Boolean.class)
                .single();
    }

    private static OffsetDateTime toTimestamp(Instant t) {
        return t == null ? null : OffsetDateTime.ofInstant(t, ZoneOffset.UTC);
    }
}