package com.spatialcam.server.clip;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import lombok.RequiredArgsConstructor;

/** Postgres 구현: 조각 행 upsert + 그 조각의 segment_episodes 교체. */
@Repository
@RequiredArgsConstructor
public class JdbcSegmentStore implements SegmentStore {

    // (xmax = 0): 새 행이면 true — 로그의 최초 수신/재전송 구분용(JdbcClipStore 와 같은 방법)
    private static final String UPSERT = """
            insert into recording_segments (camera_id, run_id, segment_index, start_wall_ms, end_wall_ms, segment_end,
                                            content_type, init_size, total_bytes, truncated, object_key)
            values (:camera, :run, :index, :start, :end, :segmentEnd, :contentType, :initSize, :totalBytes, :truncated,
                    :objectKey)
            on conflict (camera_id, run_id, segment_index) do update set
                start_wall_ms = excluded.start_wall_ms,
                end_wall_ms   = excluded.end_wall_ms,
                segment_end   = excluded.segment_end,
                content_type  = excluded.content_type,
                init_size     = excluded.init_size,
                total_bytes   = excluded.total_bytes,
                truncated     = excluded.truncated,
                object_key    = excluded.object_key,
                received_at   = now()
            returning (xmax = 0) as inserted
            """;

    private final JdbcClient jdbc;

    @Override
    @Transactional
    public boolean upsert(SegmentRecord s) {
        boolean inserted = jdbc.sql(UPSERT)
                .param("camera", s.cameraId())
                .param("run", s.runId())
                .param("index", s.segmentIndex())
                .param("start", s.startWallMs())
                .param("end", s.endWallMs())
                .param("segmentEnd", s.segmentEnd())
                .param("contentType", s.contentType())
                .param("initSize", s.initSize())
                .param("totalBytes", s.totalBytes())
                .param("truncated", s.truncated())
                .param("objectKey", s.objectKey())
                .query(Boolean.class).single();
        jdbc.sql("delete from segment_episodes where camera_id = :camera and run_id = :run and segment_index = :index")
                .param("camera", s.cameraId()).param("run", s.runId()).param("index", s.segmentIndex()).update();
        for (String episode : s.episodeIds()) {
            jdbc.sql("""
                            insert into segment_episodes (camera_id, episode_id, run_id, segment_index)
                            values (:camera, :episode, :run, :index)
                            """)
                    .param("camera", s.cameraId()).param("episode", episode)
                    .param("run", s.runId()).param("index", s.segmentIndex()).update();
        }
        return inserted;
    }

    @Override
    public void lockRun(String cameraId, String runId) {
        jdbc.sql("select pg_advisory_xact_lock(hashtextextended(:k, 0))")
                .param("k", SegmentStore.lockKey(cameraId, runId)).query((rs, n) -> 1).list();
    }
}
