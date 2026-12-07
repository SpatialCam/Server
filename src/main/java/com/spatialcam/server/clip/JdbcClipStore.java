package com.spatialcam.server.clip;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import com.spatialcam.server.storage.StorageDeletions;
import com.spatialcam.server.storage.StoragePurger;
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
                keyframe_key = case when cast(:dropKeyframe as boolean) then null
                                    else coalesce(excluded.keyframe_key, clips.keyframe_key) end,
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
    private final StorageDeletions deletions;
    private final StoragePurger purger;

    @Override
    @Transactional
    public Saved save(ClipRecord c) {
        String lock = ClipStore.lockKey(c.cameraId(), c.eventId());
        jdbc.sql("select pg_advisory_xact_lock(hashtextextended(:k, 0))").param("k", lock).query((rs, n) -> 1).list();
        // 잠금 뒤에 읽는다: 삭제가 먼저 커밋됐으면 여기서 보인다(read committed)
        Set<String> gone = deletedAmong(c.eventId(), c.cameraId(), c.extraEventIds());
        List<String> live = c.extraEventIds().stream().filter(id -> !gone.contains(id)).toList();
        if (gone.contains(c.eventId()) && live.isEmpty()) {
            // 이 클립을 쓰는 이벤트가 하나도 남지 않았다 — 행을 쓰지 않는다. 방금 올라온 오브젝트는 커밋 뒤 purger 가 지운다
            // (그 key 를 가리키는 행이 남아 있으면 purger 가 지우지 않는다 — StorageDeletions.referenced)
            deletions.enqueue(StorageDeletions.Kind.CLIP, c.objectKey(), lock);
            if (c.keyframeKey() != null) {
                deletions.enqueue(StorageDeletions.Kind.KEYFRAME, c.keyframeKey(), lock);
            }
            kickPurgerAfterCommit();
            return Saved.DELETED;
        }
        // 대표만 지워지고 연결이 남았으면 행은 그대로 쓴다(대표 event_id 는 클립의 키일 뿐 — 남은 이벤트가 이 클립을 본다).
        // 대표 프레임은 지운 이벤트의 사진이라 남기지 않는다: key 를 null 로 쓰고, 이번에 올라온 것과 행에 남아 있던 것을 지운다.
        boolean repGone = gone.contains(c.eventId());
        if (repGone) {
            Set<String> frames = new HashSet<>(jdbc.sql(
                            "select keyframe_key from clips where event_id = :id and keyframe_key is not null")
                    .param("id", c.eventId()).query(String.class).list());
            if (c.keyframeKey() != null) {
                frames.add(c.keyframeKey());
            }
            for (String frame : frames) {
                deletions.enqueue(StorageDeletions.Kind.KEYFRAME, frame, lock);
            }
            if (!frames.isEmpty()) {
                kickPurgerAfterCommit();
            }
        }
        boolean inserted = upsertClip(c, repGone);
        if (live.isEmpty()) {
            jdbc.sql(DROP_ALL_LINKS).param("clipEventId", c.eventId()).update();
        } else {
            jdbc.sql(DROP_STALE_LINKS)
                    .param("clipEventId", c.eventId())
                    .param("eventIds", live)
                    .update();
        }
        for (String linked : live) {
            jdbc.sql(UPSERT_LINK)
                    .param("eventId", linked)
                    .param("clipEventId", c.eventId())
                    .param("cameraId", c.cameraId())
                    .update();
        }
        return inserted ? Saved.FIRST : Saved.AGAIN;
    }

    @Override
    public boolean allDeleted(String eventId, String cameraId, List<String> extraEventIds) {
        Set<String> gone = deletedAmong(eventId, cameraId, extraEventIds);
        return gone.contains(eventId) && gone.containsAll(extraEventIds);
    }

    /** 대표·연결 이벤트 중 그 카메라에서 지워진 것(V23). */
    private Set<String> deletedAmong(String eventId, String cameraId, List<String> extraEventIds) {
        List<String> ids = new ArrayList<>(extraEventIds);
        ids.add(eventId);
        return new HashSet<>(jdbc.sql(
                        "select event_id from deleted_events where camera_id = :camera and event_id in (:ids)")
                .param("camera", cameraId).param("ids", ids).query(String.class).list());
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

    /** 대기열에 적은 것을 커밋 뒤 바로 지우게 깨운다(안 깨워도 주기 sweep 이 지운다). */
    private void kickPurgerAfterCommit() {
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                purger.kick();
            }
        });
    }

    private boolean upsertClip(ClipRecord c, boolean dropKeyframe) {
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
                .param("keyframeKey", dropKeyframe ? null : c.keyframeKey(), Types.VARCHAR)
                .param("dropKeyframe", dropKeyframe)
                .query(Boolean.class)
                .optional()
                .orElseThrow(() -> new ClipOwnershipConflict(c.eventId(), c.cameraId()));
    }

    private static OffsetDateTime toTimestamp(Instant t) {
        return t == null ? null : OffsetDateTime.ofInstant(t, ZoneOffset.UTC);
    }
}