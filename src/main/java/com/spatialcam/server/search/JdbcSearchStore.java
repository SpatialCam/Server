package com.spatialcam.server.search;

import java.sql.Types;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import lombok.RequiredArgsConstructor;

@Repository
@RequiredArgsConstructor
public class JdbcSearchStore implements SearchStore {

    /**
     * 필터만 질의를 Qdrant scroll 이 아니라 Postgres 로 하는 이유: 원본이라 인덱싱 지연·포기와 무관하게 조건에 맞는 이벤트가
     * 전부 나오고, 접기(episode 마다 최신 1건)·최신순을 한 문장으로 끝낸다. 시각은 events_camera_time_idx 로 좁힌다.
     * 시간대는 hour_kst 와 같은 정의 — Asia/Seoul 기준 시.
     */
    private static final String NEWEST = """
            select event_id, episode_key from (
                select e.event_id, e.wall_time, %1$s as episode_key,
                       row_number() over (partition by %1$s order by e.wall_time desc, e.event_id desc) as rn
                from events e
                where e.camera_id in (:cameras)
                  and e.type in (1, 2, 3)
                  %%s
            ) x
            where rn = 1
            order by wall_time desc, event_id desc
            limit :limit
            """.formatted(JdbcEventIndexStore.EPISODE_KEY);

    private final JdbcClient jdbc;

    @Override
    public Set<String> ownedCameras(long ownerId) {
        return new LinkedHashSet<>(jdbc.sql("select camera_id from cameras where owner_id = :owner order by camera_id")
                .param("owner", ownerId)
                .query(String.class)
                .list());
    }

    @Override
    public List<Folded> newest(Set<String> cameraIds, Instant from, Instant to, Set<Integer> hoursKst, int limit) {
        if (cameraIds.isEmpty()) {
            throw new IllegalArgumentException("camera filter is required (owner isolation)");
        }
        StringBuilder where = new StringBuilder();
        if (from != null) {
            where.append(" and e.wall_time >= :from and e.wall_time < :to");
        }
        if (hoursKst != null) {
            where.append(" and extract(hour from e.wall_time at time zone 'Asia/Seoul')::int in (:hours)");
        }
        JdbcClient.StatementSpec sql = jdbc.sql(NEWEST.formatted(where))
                .param("cameras", cameraIds)
                .param("limit", limit);
        if (from != null) {
            sql = sql.param("from", OffsetDateTime.ofInstant(from, ZoneOffset.UTC), Types.TIMESTAMP_WITH_TIMEZONE)
                    .param("to", OffsetDateTime.ofInstant(to, ZoneOffset.UTC), Types.TIMESTAMP_WITH_TIMEZONE);
        }
        if (hoursKst != null) {
            sql = sql.param("hours", hoursKst);
        }
        return sql.query((rs, n) -> new Folded(rs.getString("event_id"), rs.getString("episode_key"))).list();
    }
}
