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

/**
 * Postgres 구현. 카메라 조건을 모든 문장에 건다(episode_id·run_id 는 엣지가 정하는 문자열 — 심층 방어).
 * events (camera_id, payload->>'episode_id') where type = 1 인덱스(V21)가 체류 이벤트 조회를 받친다.
 */
@Repository
@RequiredArgsConstructor
public class JdbcRecordingStore implements RecordingStore {

    /** STARTED·ENDED 가 같은 episode_start_wall_ms 를 싣는다(proto) — 어느 쪽이 와도 읽는다. 0 은 모름. */
    private static final String TIMES_CTE = """
            t as (
                select e.payload ->> 'episode_id' as episode_id,
                       max(case when e.payload ->> 'episode_start_wall_ms' ~ '^[0-9]{1,18}$'   -- 이상값이 500 이 되지 않게
                                then nullif((e.payload ->> 'episode_start_wall_ms')::bigint, 0) end) as episode_start_ms,
                       min(case when coalesce(e.payload ->> 'phase', '') not in ('LOITERING_PHASE_ENDED', '2')
                                then (extract(epoch from e.wall_time) * 1000)::bigint end) as started_ms,
                       max(case when e.payload ->> 'phase' in ('LOITERING_PHASE_ENDED', '2')
                                then (extract(epoch from e.wall_time) * 1000)::bigint end) as ended_ms
                from events e
                where e.camera_id = :camera and e.type = 1 and e.payload ->> 'episode_id' in (:episodes)
                group by 1
            )""";

    private static final String TIMES = "with " + TIMES_CTE + " select * from t";

    /**
     * 적힌 run 마다 요약(마지막으로 적힌 끝·닫힘·마지막 수신·가장 늦은 start)과, 창 근처 조각만:
     * start < 마지막으로 적힌 끝 이고 end > 체류 시작 − 여유. 체류 시작을 모르면(이벤트 없음) 조각을 읽지 않는다(연결하지 않음).
     */
    private static final String RUNS = """
            with %s,
            w as (
                select se.episode_id, se.run_id, max(s.end_wall_ms) as last_written_end
                from segment_episodes se
                join recording_segments s using (camera_id, run_id, segment_index)
                where se.camera_id = :camera and se.episode_id in (:episodes)
                group by se.episode_id, se.run_id
            ),
            r as (
                select w.*, agg.closed, agg.last_received, agg.max_start,
                       coalesce(t.episode_start_ms, t.started_ms + 500) - :margin as window_start
                from w
                left join t on t.episode_id = w.episode_id
                cross join lateral (
                    select bool_or(x.segment_end in (2, 3)) as closed, max(x.received_at) as last_received,
                           max(x.start_wall_ms) as max_start
                    from recording_segments x where x.camera_id = :camera and x.run_id = w.run_id) agg
            )
            select r.episode_id, r.run_id, r.last_written_end, r.closed, r.last_received, r.max_start,
                   s.segment_index, s.start_wall_ms, s.end_wall_ms, s.segment_end, s.content_type, s.init_size,
                   s.total_bytes, s.object_key, s.received_at
            from r
            left join recording_segments s on s.camera_id = :camera and s.run_id = r.run_id
                 and s.start_wall_ms < r.last_written_end and s.end_wall_ms > r.window_start
            order by r.episode_id, r.run_id, s.segment_index
            """.formatted(TIMES_CTE);

    private final JdbcClient jdbc;

    @Override
    public Map<String, EpisodeTimes> times(String cameraId, Collection<String> episodeIds) {
        Map<String, EpisodeTimes> times = new HashMap<>();
        if (episodeIds.isEmpty()) {
            return times;
        }
        jdbc.sql(TIMES).param("camera", cameraId).param("episodes", episodeIds).query(rs -> {
            times.put(rs.getString("episode_id"), new EpisodeTimes(
                    rs.getObject("episode_start_ms", Long.class),
                    rs.getObject("started_ms", Long.class),
                    rs.getObject("ended_ms", Long.class)));
        });
        return times;
    }

    @Override
    public Map<String, Raw> load(String cameraId, Collection<String> episodeIds, long linkMarginMs) {
        Map<String, Raw> out = new LinkedHashMap<>();
        if (episodeIds.isEmpty()) {
            return out;
        }
        Map<String, EpisodeTimes> times = times(cameraId, episodeIds);
        Map<String, Map<String, List<Segment>>> segments = new LinkedHashMap<>();
        Map<String, Map<String, Run>> summaries = new LinkedHashMap<>();
        jdbc.sql(RUNS).param("camera", cameraId).param("episodes", episodeIds).param("margin", linkMarginMs).query(rs -> {
            String ep = rs.getString("episode_id");
            String run = rs.getString("run_id");
            List<Segment> list = segments.computeIfAbsent(ep, k -> new LinkedHashMap<>())
                    .computeIfAbsent(run, k -> new ArrayList<>());
            summaries.computeIfAbsent(ep, k -> new LinkedHashMap<>()).computeIfAbsent(run, k -> {
                try {
                    return new Run(list, rs.getLong("last_written_end"), rs.getBoolean("closed"),
                            rs.getTimestamp("last_received").toInstant(), rs.getLong("max_start"));
                } catch (java.sql.SQLException e) {
                    throw new IllegalStateException(e);
                }
            });
            if (rs.getObject("segment_index") != null) {
                list.add(new Segment(run, rs.getInt("segment_index"), rs.getLong("start_wall_ms"),
                        rs.getLong("end_wall_ms"), rs.getInt("segment_end"), rs.getString("content_type"),
                        rs.getInt("init_size"), rs.getLong("total_bytes"), rs.getString("object_key"),
                        rs.getTimestamp("received_at").toInstant()));
            }
        });
        summaries.forEach((ep, runs) -> out.put(ep, new Raw(times.getOrDefault(ep, new EpisodeTimes(null, null, null)), runs)));
        return out;
    }

    @Override
    public Map<String, String> startedKeyframes(String cameraId, Collection<String> episodeIds) {
        Map<String, String> out = new HashMap<>();
        if (episodeIds.isEmpty()) {
            return out;
        }
        // STARTED = ENDED 가 아닌 체류 이벤트(TIMES_CTE 의 started_ms 와 같은 판정 — UNSPECIFIED·모르는 값은 STARTED)
        jdbc.sql("""
                        select distinct on (e.payload ->> 'episode_id') e.payload ->> 'episode_id' as episode_id, c.keyframe_key
                        from events e
                        join clips c on c.event_id = e.event_id and c.camera_id = e.camera_id
                        where e.camera_id = :camera and e.type = 1 and e.payload ->> 'episode_id' in (:episodes)
                          and coalesce(e.payload ->> 'phase', '') not in ('LOITERING_PHASE_ENDED', '2')
                          and c.keyframe_key is not null
                        order by e.payload ->> 'episode_id', e.wall_time, e.event_id
                        """)
                .param("camera", cameraId).param("episodes", episodeIds)
                .query(rs -> {
                    out.put(rs.getString("episode_id"), rs.getString("keyframe_key"));
                });
        return out;
    }

    @Override
    public java.util.Optional<CameraEpisode> ownedEpisode(long ownerId, String eventId) {
        return jdbc.sql("""
                        select e.camera_id, e.payload ->> 'episode_id' as episode_id from events e
                        where e.event_id = :id and e.type = 1 and coalesce(e.payload ->> 'episode_id', '') <> ''
                          and e.camera_id in (select camera_id from cameras where owner_id = :owner)
                        """)
                .param("id", eventId).param("owner", ownerId)
                .query((rs, n) -> new CameraEpisode(rs.getString(1), rs.getString(2))).optional();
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
