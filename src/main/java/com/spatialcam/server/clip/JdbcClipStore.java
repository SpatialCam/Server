package com.spatialcam.server.clip;

import java.sql.Types;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import lombok.RequiredArgsConstructor;

/**
 * Postgres 구현. 클립 행 INSERT … ON CONFLICT DO UPDATE + 연결(V17) 교체를 한 트랜잭션으로 (반환 = 커밋 완료).
 */
@Repository
@RequiredArgsConstructor
public class JdbcClipStore implements ClipStore {

    // RETURNING (xmax = 0): PostgreSQL 에서 이 문장이 새 행을 넣었으면 true, 기존 행을 갱신했으면 false.
    // (갱신된 행은 xmax 에 이 트랜잭션 id 가 기록된다) — 로그에서 최초 수신/재전송 구분용.
    // where clips.camera_id = excluded.camera_id: 다른 카메라의 행은 덮어쓰지 않는다 → 0행(빈 결과) → ClipOwnershipConflict.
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
            where clips.camera_id = excluded.camera_id
            returning (xmax = 0) as inserted
            """;

    /**
     * 이번 헤더 목록에 없는 옛 연결을 지운다(재전송이 다른 목록을 실었을 때 — 마지막 헤더가 그 클립의 연결이다).
     * 목록이 비었으면 그 클립의 연결 전부("in ()" 는 SQL 오류라 문장을 나눈다).
     */
    private static final String DROP_ALL_LINKS = "delete from clip_event_links where clip_event_id = :clipEventId";
    private static final String DROP_STALE_LINKS = DROP_ALL_LINKS + " and event_id not in (:eventIds)";

    /** 재전송은 같은 행 — camera_id 는 대표 클립과 같게 맞춘다(인증된 기기, 헤더 검사 통과). */
    private static final String UPSERT_LINK = """
            insert into clip_event_links (event_id, clip_event_id, camera_id)
            values (:eventId, :clipEventId, :cameraId)
            on conflict (event_id, clip_event_id) do update set camera_id = excluded.camera_id
            """;

    private final JdbcClient jdbc;

    @Override
    @Transactional
    public boolean upsert(ClipRecord c) {
        boolean inserted = upsertClip(c);
        if (c.extraEventIds().isEmpty()) {
            jdbc.sql(DROP_ALL_LINKS).param("clipEventId", c.eventId()).update();
        } else {
            jdbc.sql(DROP_STALE_LINKS)
                    .param("clipEventId", c.eventId())
                    .param("eventIds", c.extraEventIds())
                    .update();
        }
        for (String linked : c.extraEventIds()) {
            jdbc.sql(UPSERT_LINK)
                    .param("eventId", linked)
                    .param("clipEventId", c.eventId())
                    .param("cameraId", c.cameraId())
                    .update();
        }
        return inserted;
    }

    @Override
    public boolean ownedByAnotherCamera(String eventId, String cameraId) {
        return jdbc.sql("""
                        select exists(select 1 from clips where event_id = :id and camera_id <> :camera)
                            or exists(select 1 from events where event_id = :id and camera_id <> :camera)
                        """)
                .param("id", eventId)
                .param("camera", cameraId)
                .query(Boolean.class)
                .single();
    }

    private boolean upsertClip(ClipRecord c) {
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
                .optional()
                .orElseThrow(() -> new ClipOwnershipConflict(c.eventId(), c.cameraId()));
    }

    private static OffsetDateTime toTimestamp(Instant t) {
        return t == null ? null : OffsetDateTime.ofInstant(t, ZoneOffset.UTC);
    }
}