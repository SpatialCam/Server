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

import com.spatialcam.server.profile.LocalIdResolution;

import lombok.RequiredArgsConstructor;

@Repository
@RequiredArgsConstructor
public class JdbcSearchStore implements SearchStore {

    /**
     * 필터만 질의를 Qdrant scroll 이 아니라 Postgres 로 하는 이유: 원본이라 인덱싱 지연·포기와 무관하게 조건에 맞는 이벤트가
     * 전부 나오고, 접기(episode 마다 최신 1건)·최신순을 한 문장으로 끝낸다. 시각은 events_camera_time_idx 로 좁힌다.
     * 시간대는 hour_kst 와 같은 정의 — Asia/Seoul 기준 시.
     */
    /** 인덱싱·검색 대상 type(proto LOITERING / FALL / TRANSIT — rag_design 4절). */
    static final String INDEXED_TYPES = "(1, 2, 3)";

    private static final String NEWEST = """
            select event_id, episode_key from (
                select e.event_id, e.wall_time, %1$s as episode_key,
                       row_number() over (partition by %1$s order by e.wall_time desc, e.event_id desc) as rn
                from events e
                where e.camera_id in (:cameras)
                  and e.type in %2$s
                  %%s
            ) x
            where rn = 1
            order by wall_time desc, event_id desc
            limit :limit
            """.formatted(JdbcEventIndexStore.EPISODE_KEY, INDEXED_TYPES);

    /**
     * 사람 조건의 참여 행(6-3 A, 별칭 pp = event_participants). 두 단계:
     * <ol>
     *   <li>좁히기(인덱스 event_participants_person_idx): 그 프로필에 연결된 적 있는 로컬 id + 서버 id 자체인 참여 행만 —
     *       없으면 내 이벤트 전체에 as-of 해석이 돈다.</li>
     *   <li>확정: as-of 규칙으로 풀린 프로필이 그 사람일 때만(번호 재사용 전의 다른 사람, 연결 해제 뒤 이벤트는 빠진다).</li>
     * </ol>
     * 사람만(class 0 — 규칙 1). 주체·동반 구분 없음(2절 16번).
     */
    private static final String PERSON_ROWS = """
            from event_participants pp
            %s
            where pp.camera_id in (:cameras)
              and pp.class_id = %d
              and pp.profile_id in (select u.local_id from unknowns u
                                    where u.profile_id in (:pids) and u.camera_id in (:cameras)
                                    union all
                                    select p.profile_id from profiles p where p.profile_id in (:pids))
              and who.profile_id in (:pids)
            """.formatted(LocalIdResolution.join("who", "pp.camera_id", "pp.profile_id", "pp.class_id", "pp.wall_time"),
            LocalIdResolution.PERSON_CLASS_ID);

    private static final String EVENTS_WITH_PEOPLE = """
            select pp.event_id, max(pp.wall_time) as w
            %s
              and exists (select 1 from events e where e.event_id = pp.event_id and e.type in %s)
              %%s
            group by pp.event_id
            order by w desc, pp.event_id desc
            limit :limit
            """.formatted(PERSON_ROWS, INDEXED_TYPES);

    private static final String PROFILE_NAMES = """
            select p.name, p.profile_id
            from profiles p
            join cameras c on c.camera_id = p.camera_id
            where c.owner_id = :owner and not p.deleted and p.name is not null and btrim(p.name) <> ''
            order by p.name, p.profile_id
            """;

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
        return newest(cameraIds, from, to, hoursKst, null, limit);
    }

    @Override
    public List<Folded> newest(Set<String> cameraIds, Instant from, Instant to, Set<Integer> hoursKst,
                               Set<String> profileIds, int limit) {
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
        if (profileIds != null) {
            where.append(" and exists (select 1 ").append(PERSON_ROWS).append(" and pp.event_id = e.event_id)");
        }
        JdbcClient.StatementSpec sql = jdbc.sql(NEWEST.formatted(where))
                .param("cameras", cameraIds)
                .param("limit", limit);
        if (profileIds != null) {
            if (profileIds.isEmpty()) {
                return List.of();
            }
            sql = sql.param("pids", profileIds);
        }
        if (from != null) {
            sql = sql.param("from", OffsetDateTime.ofInstant(from, ZoneOffset.UTC), Types.TIMESTAMP_WITH_TIMEZONE)
                    .param("to", OffsetDateTime.ofInstant(to, ZoneOffset.UTC), Types.TIMESTAMP_WITH_TIMEZONE);
        }
        if (hoursKst != null) {
            sql = sql.param("hours", hoursKst);
        }
        return sql.query((rs, n) -> new Folded(rs.getString("event_id"), rs.getString("episode_key"))).list();
    }

    @Override
    public java.util.Map<String, Set<String>> profileNames(long ownerId) {
        java.util.Map<String, Set<String>> names = new java.util.LinkedHashMap<>();
        jdbc.sql(PROFILE_NAMES).param("owner", ownerId).query((rs, n) -> {
            names.computeIfAbsent(rs.getString("name").strip(), k -> new LinkedHashSet<>()).add(rs.getString("profile_id"));
            return null;
        }).list();
        return names;
    }

    @Override
    public List<String> eventsWithPeople(Set<String> cameraIds, Set<String> profileIds, Instant from, Instant to,
                                         int limit) {
        if (cameraIds.isEmpty()) {
            throw new IllegalArgumentException("camera filter is required (owner isolation)");
        }
        if (profileIds.isEmpty()) {
            return List.of();
        }
        String range = from == null ? "" : "and pp.wall_time >= :from and pp.wall_time < :to";
        JdbcClient.StatementSpec sql = jdbc.sql(EVENTS_WITH_PEOPLE.formatted(range))
                .param("cameras", cameraIds)
                .param("pids", profileIds)
                .param("limit", limit);
        if (from != null) {
            sql = sql.param("from", OffsetDateTime.ofInstant(from, ZoneOffset.UTC), Types.TIMESTAMP_WITH_TIMEZONE)
                    .param("to", OffsetDateTime.ofInstant(to, ZoneOffset.UTC), Types.TIMESTAMP_WITH_TIMEZONE);
        }
        return sql.query((rs, n) -> rs.getString("event_id")).list();
    }
}
