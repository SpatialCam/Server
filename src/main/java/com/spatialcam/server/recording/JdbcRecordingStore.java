package com.spatialcam.server.recording;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import lombok.RequiredArgsConstructor;

/** Postgres 구현. 카메라 조건을 모든 문장에 건다(episode_id·run_id 는 엣지가 정하는 문자열 — 심층 방어). */
@Repository
@RequiredArgsConstructor
public class JdbcRecordingStore implements RecordingStore {

    private static final String TIMES = """
            select e.payload ->> 'episode_id' as episode_id,
                   max(case when coalesce(e.payload ->> 'phase', '') not in ('LOITERING_PHASE_ENDED', '2')
                            then nullif(e.payload ->> 'episode_start_wall_ms', '')::bigint end) as episode_start_ms,
                   min(case when coalesce(e.payload ->> 'phase', '') not in ('LOITERING_PHASE_ENDED', '2')
                            then (extract(epoch from e.wall_time) * 1000)::bigint end) as started_ms,
                   max(case when e.payload ->> 'phase' in ('LOITERING_PHASE_ENDED', '2')
                            then (extract(epoch from e.wall_time) * 1000)::bigint end) as ended_ms
            from events e
            where e.camera_id = :camera and e.type = 1 and e.payload ->> 'episode_id' in (:episodes)
            group by 1
            """;

    /** 적힌 run 마다 그 run 의 조각 전부 + 그 episode 가 적힌 마지막 조각 끝. */
    private static final String SEGMENTS = """
            with written as (
                select episode_id, run_id, max(s.end_wall_ms) as last_written_end
                from segment_episodes se
                join recording_segments s using (camera_id, run_id, segment_index)
                where se.camera_id = :camera and se.episode_id in (:episodes)
                group by episode_id, run_id
            )
            select w.episode_id, w.last_written_end, s.run_id, s.segment_index, s.start_wall_ms, s.end_wall_ms,
                   s.segment_end, s.content_type, s.init_size, s.total_bytes, s.object_key, s.received_at
            from written w
            join recording_segments s on s.camera_id = :camera and s.run_id = w.run_id
            order by w.episode_id, s.run_id, s.segment_index
            """;

    private final JdbcClient jdbc;

    @Override
    public Map<String, Raw> load(String cameraId, Collection<String> episodeIds) {
        Map<String, Raw> out = new LinkedHashMap<>();
        if (episodeIds.isEmpty()) {
            return out;
        }
        Map<String, EpisodeTimes> times = new HashMap<>();
        jdbc.sql(TIMES).param("camera", cameraId).param("episodes", episodeIds).query(rs -> {
            times.put(rs.getString("episode_id"), new EpisodeTimes(
                    (Long) rs.getObject("episode_start_ms", Long.class),
                    (Long) rs.getObject("started_ms", Long.class),
                    (Long) rs.getObject("ended_ms", Long.class)));
        });
        Map<String, Map<String, List<Segment>>> runs = new LinkedHashMap<>();
        Map<String, Map<String, Long>> lastWritten = new HashMap<>();
        jdbc.sql(SEGMENTS).param("camera", cameraId).param("episodes", episodeIds).query(rs -> {
            String ep = rs.getString("episode_id");
            String run = rs.getString("run_id");
            runs.computeIfAbsent(ep, k -> new LinkedHashMap<>()).computeIfAbsent(run, k -> new ArrayList<>())
                    .add(new Segment(run, rs.getInt("segment_index"), rs.getLong("start_wall_ms"),
                            rs.getLong("end_wall_ms"), rs.getInt("segment_end"), rs.getString("content_type"),
                            rs.getInt("init_size"), rs.getLong("total_bytes"), rs.getString("object_key"),
                            rs.getTimestamp("received_at").toInstant()));
            lastWritten.computeIfAbsent(ep, k -> new HashMap<>()).put(run, rs.getLong("last_written_end"));
        });
        runs.forEach((ep, byRun) -> out.put(ep, new Raw(times.getOrDefault(ep, new EpisodeTimes(null, null, null)),
                byRun, lastWritten.get(ep))));
        return out;
    }

    @Override
    public Map<String, CameraEpisode> episodesOf(Collection<String> eventIds) {
        Map<String, CameraEpisode> out = new HashMap<>();
        if (eventIds.isEmpty()) {
            return out;
        }
        jdbc.sql("""
                        select event_id, camera_id, payload ->> 'episode_id' as episode_id from events
                        where event_id in (:ids) and type = 1 and coalesce(payload ->> 'episode_id', '') <> ''
                        """)
                .param("ids", eventIds)
                .query(rs -> {
                    out.put(rs.getString("event_id"), new CameraEpisode(rs.getString("camera_id"), rs.getString("episode_id")));
                });
        return out;
    }

    @Override
    public List<String> eventsOf(String cameraId, Collection<String> episodeIds) {
        if (episodeIds.isEmpty()) {
            return List.of();
        }
        return jdbc.sql("""
                        select event_id from events
                        where camera_id = :camera and type = 1 and payload ->> 'episode_id' in (:episodes)
                        """)
                .param("camera", cameraId).param("episodes", episodeIds).query(String.class).list();
    }
}
