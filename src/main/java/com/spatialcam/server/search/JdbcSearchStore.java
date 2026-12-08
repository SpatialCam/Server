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

    private static final String EPISODE_LATEST = """
            select distinct on (e.payload ->> 'episode_id')
                   e.payload ->> 'episode_id' as episode_id, e.payload ->> 'phase' as phase,
                   e.payload ->> 'dwell_sec' as dwell_sec
            from events e
            where e.camera_id in (:cameras) and e.type = 1 and e.payload ->> 'episode_id' in (:episodes)
            order by e.payload ->> 'episode_id', e.wall_time desc, e.event_id desc
            """;

    /** 접힌 SETTLED → 그것을 접은 STARTED(판정이 가장 이른 것)의 episode 키. 별칭 e 가 STARTED(EPISODE_KEY 가 e 를 쓴다). */
    private static final String ARRIVAL_EPISODES = """
            select distinct on (s.event_id) s.event_id, %1$s as episode_key
            from events s join events e on %2$s
            where s.camera_id in (:cameras) and s.event_id in (:ids)
            order by s.event_id, %3$s, e.event_id
            """.formatted(JdbcEventIndexStore.EPISODE_KEY, com.spatialcam.server.event.EventFolds.pair("s", "e"),
                    com.spatialcam.server.event.EventFolds.judgedMs("e"));

    @Override
    public java.util.Map<String, String> arrivalEpisodes(Set<String> cameraIds, java.util.Collection<String> eventIds) {
        java.util.Map<String, String> out = new java.util.HashMap<>();
        if (cameraIds.isEmpty() || eventIds.isEmpty()) {
            return out;
        }
        jdbc.sql(ARRIVAL_EPISODES).param("cameras", cameraIds).param("ids", eventIds)
                .query(rs -> {
                    out.put(rs.getString("event_id"), rs.getString("episode_key"));
                });
        return out;
    }

    @Override
    public java.util.Map<String, EpisodeState> episodeLatest(Set<String> cameraIds, Set<String> episodeIds) {
        if (cameraIds.isEmpty() || episodeIds.isEmpty()) {
            return java.util.Map.of();
        }
        java.util.Map<String, EpisodeState> out = new java.util.HashMap<>();
        jdbc.sql(EPISODE_LATEST).param("cameras", cameraIds).param("episodes", episodeIds)
                .query((rs, n) -> out.put(rs.getString("episode_id"),
                        new EpisodeState(rs.getString("phase"), rs.getString("dwell_sec"))))
                .list();
        return out;
    }

    /** 자리: 첫 %s = 종류 조건(기본 인덱싱 대상 1·2·3, 종류 조건이 있으면 그 값), 둘째 %s = 그 밖의 조건. */
    private static final String NEWEST = """
            select event_id, episode_key from (
                select e.event_id, e.wall_time, %1$s as episode_key,
                       row_number() over (partition by %1$s order by e.wall_time desc, e.event_id desc) as rn
                from events e
                where e.camera_id in (:cameras)
                  and %%s
                  %%s
            ) x
            where rn = 1
            order by wall_time desc, event_id desc
            limit :limit
            """.formatted(JdbcEventIndexStore.EPISODE_KEY);

    private static final String INDEXED_TYPE_CLAUSE = "e.type in " + INDEXED_TYPES;

    /** proto UNKNOWN_DETECTED — 고르면 피드와 같이 삭제된 사람의 감지 기록은 뺀다(표시 단계에서 빠져 결과가 모자라지 않게). */
    private static final int UNKNOWN_DETECTED = 4;

    /**
     * 위치 조건(별칭 ep = event_places, 이벤트 별칭 e) — 여러 위치는 ANY. 파라미터 :pc{i}·:pr{i}. 값은 서버가 검증한 가구 id·관계 숫자.
     */
    static String placeClause(List<ParsedQuery.Place> places) {
        StringBuilder any = new StringBuilder();
        for (int i = 0; i < places.size(); i++) {
            any.append(i == 0 ? "" : " or ").append("(ep.class_id = :pc").append(i);
            if (places.get(i).relation() != null) {
                any.append(" and ep.relation = :pr").append(i);
            }
            any.append(")");
        }
        return " and exists (select 1 from event_places ep where ep.event_id = e.event_id and (" + any + "))";
    }

    static JdbcClient.StatementSpec placeParams(JdbcClient.StatementSpec sql, List<ParsedQuery.Place> places) {
        for (int i = 0; i < places.size(); i++) {
            ParsedQuery.Place p = places.get(i);
            sql = sql.param("pc" + i, p.classId());
            if (p.relation() != null) {
                sql = sql.param("pr" + i, SearchVocabulary.Relation.valueOf(p.relation()).code());
            }
        }
        return sql;
    }

    private static final String EVENTS_AT_PLACES = """
            select e.event_id
            from events e
            where e.camera_id in (:cameras)
              and e.type in %s
              %%s
            order by e.wall_time desc, e.event_id desc
            limit :limit
            """.formatted(INDEXED_TYPES);

    @Override
    public List<String> eventsAtPlaces(Set<String> cameraIds, List<ParsedQuery.Place> places, Instant from, Instant to,
                                       int limit) {
        if (cameraIds.isEmpty()) {
            throw new IllegalArgumentException("camera filter is required (owner isolation)");
        }
        if (places.isEmpty()) {
            return List.of();
        }
        String range = from == null ? "" : "and e.wall_time >= :from and e.wall_time < :to";
        JdbcClient.StatementSpec sql = jdbc.sql(EVENTS_AT_PLACES.formatted(range + placeClause(places)))
                .param("cameras", cameraIds)
                .param("limit", limit);
        sql = placeParams(sql, places);
        if (from != null) {
            sql = sql.param("from", OffsetDateTime.ofInstant(from, ZoneOffset.UTC), Types.TIMESTAMP_WITH_TIMEZONE)
                    .param("to", OffsetDateTime.ofInstant(to, ZoneOffset.UTC), Types.TIMESTAMP_WITH_TIMEZONE);
        }
        return sql.query((rs, n) -> rs.getString("event_id")).list();
    }

    /**
     * 체류 이벤트(별칭 st — STARTED 또는 ENDED) → 같은 체류의 ENDED(en) 중 가장 이른 것 — 피드 foldedInto(stayEnd)와 같은 짝·순서.
     * ENDED 를 넣어도 그 체류의 가장 이른 ENDED(자기 자신일 수 있다) — 필터만 질의는 체류마다 최신 1건(나중 ENDED)을 고르므로(검토 N1).
     */
    private static final String STAY_ENDS = """
            select distinct on (st.event_id) st.event_id as started_id, en.event_id as end_id
            from events st join events en on %s
            where st.camera_id in (:cameras) and st.event_id in (:ids)
            order by st.event_id, en.wall_time, en.event_id
            """.formatted(com.spatialcam.server.event.EventFolds.stayEndOf("st", "en"));

    @Override
    public java.util.Map<String, String> stayEnds(Set<String> cameraIds, java.util.Collection<String> startedIds) {
        java.util.Map<String, String> out = new java.util.HashMap<>();
        if (cameraIds.isEmpty() || startedIds.isEmpty()) {
            return out;
        }
        jdbc.sql(STAY_ENDS).param("cameras", cameraIds).param("ids", startedIds)
                .query(rs -> {
                    out.put(rs.getString("started_id"), rs.getString("end_id"));
                });
        return out;
    }

    /**
     * 사람 조건의 참여 행(6-3 A, 별칭 pp = event_participants) — 사람별 이벤트 목록(피드)과 같은 조각
     * ({@link LocalIdResolution#personRows()}, 좁히기 → as-of 확정 두 단계, 주체·동반 구분 없음). 파라미터 :cameras·:pids.
     */
    private static final String PERSON_ROWS = LocalIdResolution.personRows();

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
        return newest(cameraIds, from, to, hoursKst, profileIds, null, limit);
    }

    @Override
    public List<Folded> newestWithEveryone(Set<String> cameraIds, Instant from, Instant to, Set<Integer> hoursKst,
                                           List<Set<String>> people, int limit) {
        return newest(cameraIds, from, to, hoursKst, null, people, limit);
    }

    @Override
    public List<Folded> newest(Set<String> cameraIds, Instant from, Instant to, Set<Integer> hoursKst,
                               Set<String> profileIds, List<Set<String>> everyone, Conditions conditions, int limit) {
        return folded(cameraIds, from, to, hoursKst, profileIds, everyone, conditions == null ? Conditions.NONE : conditions,
                limit);
    }

    /**
     * "함께"(ALL) 조건 — 사람마다 참여 행 exists 하나. 사람 i 의 묶음은 :pids{i}(같은 조각을 파라미터 이름만 바꿔 쓴다). 이벤트 별칭 e.
     * 묶음이 하나라도 비면 null(아무 이벤트도 맞지 않는다).
     */
    private static String everyoneClause(List<Set<String>> people) {
        StringBuilder where = new StringBuilder();
        for (int i = 0; i < people.size(); i++) {
            if (people.get(i).isEmpty()) {
                return null;
            }
            where.append(" and exists (select 1 ").append(PERSON_ROWS.replace(":pids", ":pids" + i))
                    .append(" and pp.event_id = e.event_id)");
        }
        return where.toString();
    }

    private static JdbcClient.StatementSpec everyoneParams(JdbcClient.StatementSpec sql, List<Set<String>> people) {
        for (int i = 0; i < people.size(); i++) {
            sql = sql.param("pids" + i, people.get(i));
        }
        return sql;
    }

    private List<Folded> newest(Set<String> cameraIds, Instant from, Instant to, Set<Integer> hoursKst,
                                Set<String> profileIds, List<Set<String>> everyone, int limit) {
        return folded(cameraIds, from, to, hoursKst, profileIds, everyone, Conditions.NONE, limit);
    }

    private List<Folded> folded(Set<String> cameraIds, Instant from, Instant to, Set<Integer> hoursKst,
                                Set<String> profileIds, List<Set<String>> everyone, Conditions conditions, int limit) {
        if (cameraIds.isEmpty()) {
            throw new IllegalArgumentException("camera filter is required (owner isolation)");
        }
        StringBuilder where = new StringBuilder();
        if (everyone != null) {
            String clause = everyoneClause(everyone);
            if (everyone.isEmpty() || clause == null) {
                return List.of();
            }
            where.append(clause);
        }
        if (from != null) {
            where.append(" and e.wall_time >= :from and e.wall_time < :to");
        }
        if (hoursKst != null) {
            where.append(" and extract(hour from e.wall_time at time zone 'Asia/Seoul')::int in (:hours)");
        }
        if (profileIds != null) {
            where.append(" and exists (select 1 ").append(PERSON_ROWS).append(" and pp.event_id = e.event_id)");
        }
        String typeClause = INDEXED_TYPE_CLAUSE;
        if (!conditions.types().isEmpty()) {
            typeClause = "e.type in (:types)";
            if (conditions.types().contains(UNKNOWN_DETECTED)) {
                where.append(" and ").append(com.spatialcam.server.event.JdbcEventFeedStore.NOT_AN_ERASED_PERSON);
            }
        }
        if (!conditions.classIds().isEmpty()) {
            where.append(" and e.class_id in (:classIds)");
        }
        if (!conditions.places().isEmpty()) {
            where.append(placeClause(conditions.places()));
        }
        JdbcClient.StatementSpec sql = jdbc.sql(NEWEST.formatted(typeClause, where))
                .param("cameras", cameraIds)
                .param("limit", limit);
        if (!conditions.types().isEmpty()) {
            sql = sql.param("types", conditions.types());
        }
        if (!conditions.classIds().isEmpty()) {
            sql = sql.param("classIds", conditions.classIds());
        }
        sql = placeParams(sql, conditions.places());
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
        if (everyone != null) {
            sql = everyoneParams(sql, everyone);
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

    private static final String EVENTS_WITH_EVERYONE = """
            select e.event_id
            from events e
            where e.camera_id in (:cameras)
              and e.type in %s
              %%s
            order by e.wall_time desc, e.event_id desc
            limit :limit
            """.formatted(INDEXED_TYPES);

    @Override
    public List<String> eventsWithEveryone(Set<String> cameraIds, List<Set<String>> people, Instant from, Instant to,
                                           int limit) {
        if (cameraIds.isEmpty()) {
            throw new IllegalArgumentException("camera filter is required (owner isolation)");
        }
        String clause = everyoneClause(people);
        if (people.isEmpty() || clause == null) {
            return List.of();
        }
        String range = from == null ? "" : "and e.wall_time >= :from and e.wall_time < :to";
        JdbcClient.StatementSpec sql = jdbc.sql(EVENTS_WITH_EVERYONE.formatted(range + clause))
                .param("cameras", cameraIds)
                .param("limit", limit);
        sql = everyoneParams(sql, people);
        if (from != null) {
            sql = sql.param("from", OffsetDateTime.ofInstant(from, ZoneOffset.UTC), Types.TIMESTAMP_WITH_TIMEZONE)
                    .param("to", OffsetDateTime.ofInstant(to, ZoneOffset.UTC), Types.TIMESTAMP_WITH_TIMEZONE);
        }
        return sql.query((rs, n) -> rs.getString("event_id")).list();
    }
}
