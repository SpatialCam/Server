package com.spatialcam.server.event;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Collection;
import java.util.List;

import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
@RequiredArgsConstructor
public class JdbcEventFeedStore implements EventFeedStore {

    /**
     * 사람 이름 두 경로:
     * (1) direct — 이벤트의 profile_id 가 서버 프로필 id 인 경우 (5단계 동기화 이후 엣지가 서버 id 로 보낼 때).
     * (2) alias  — 카메라 로컬 id(unknown-N)가 나중에 등록된 프로필에 묶인 경우: unknowns(camera_id, local_id) → profile.
     *     그래서 <b>등록 전에 찍힌 이벤트도 이름으로 보인다</b>. 같은 로컬 id 가 여러 번 감지됐으면 <b>최신 감지 행 자체</b>를
     *     따른다(unknowns_camera_local_idx 순서, 동시각은 event_id). 최신 행이 미할당이거나 삭제된 프로필이면 이름 없음 —
     *     예전 링크로 되돌아가지 않는다(엣지가 재시작 후 번호를 재사용하면 최신 행이 지금 그 번호의 사람, V3 주석).
     * 삭제된 프로필의 이름은 쓰지 않는다 (tombstone 은 이름이 이미 null). 프로필은 이벤트와 같은 카메라 것만 본다.
     * 소유 범위는 4d-1c 와 같은 서브쿼리 — 남의 카메라 이벤트는 결과에 없다.
     * unread: 읽음 지점(users.feed_seen_at)과 <b>서버 수신 시각</b>을 비교한다 (V7 주석 — 늦게 도착한 옛 이벤트도 안 읽음).
     * 지점은 클라이언트가 보여 준 항목들의 최대 수신 시각까지 간다 ({@link #markSeen}).
     */
    private static final String FEED = """
            select e.event_id, e.camera_id, e.type, e.wall_time, e.semantic_tag, e.profile_id,
                   coalesce(direct.name, alias.name) as person_name,
                   c.object_key, c.content_type, c.start_time, c.event_time, c.keyframe_key,
                   (me.feed_seen_at is null or e.received_at > me.feed_seen_at) as unread
            from events e
            join users me on me.id = :owner
            left join profiles direct
                   on direct.profile_id = e.profile_id and direct.camera_id = e.camera_id and not direct.deleted
            left join lateral (
                   select u.profile_id from unknowns u
                   where u.camera_id = e.camera_id and u.local_id = e.profile_id
                   order by u.detected_at desc, u.event_id desc
                   limit 1) lu on true
            left join profiles alias
                   on alias.profile_id = lu.profile_id and alias.camera_id = e.camera_id and not alias.deleted
            left join clips c on c.event_id = e.event_id
            where e.camera_id in (select camera_id from cameras where owner_id = :owner)
            %s
            order by e.wall_time desc, e.event_id desc
            limit :limit
            """;

    private final JdbcClient jdbc;

    @Override
    public List<FeedRow> recent(long ownerId, Instant before, int limit) {
        // before 유무로 문장을 나눈다 — ":before is null or ..." 은 타입 없는 null 파라미터라 Postgres 가 타입을 못 정한다
        JdbcClient.StatementSpec sql = before == null
                ? jdbc.sql(FEED.formatted(""))
                : jdbc.sql(FEED.formatted("and e.wall_time < :before"))
                        .param("before", OffsetDateTime.ofInstant(before, ZoneOffset.UTC), Types.TIMESTAMP_WITH_TIMEZONE);
        return sql.param("owner", ownerId)
                .param("limit", limit)
                .query((rs, n) -> new FeedRow(
                        rs.getString("event_id"),
                        rs.getString("camera_id"),
                        rs.getInt("type"),
                        instant(rs, "wall_time"),
                        rs.getString("semantic_tag"),
                        rs.getString("profile_id"),
                        rs.getString("person_name"),
                        rs.getString("object_key"),
                        rs.getString("content_type"),
                        instant(rs, "start_time"),
                        instant(rs, "event_time"),
                        rs.getString("keyframe_key"),
                        rs.getBoolean("unread")))
                .list();
    }

    @Override
    public long unreadCount(long ownerId) {
        return jdbc.sql("""
                        select count(*) from events e
                        join users me on me.id = :owner
                        where e.camera_id in (select camera_id from cameras where owner_id = :owner)
                          and (me.feed_seen_at is null or e.received_at > me.feed_seen_at)
                        """)
                .param("owner", ownerId)
                .query(Long.class)
                .single();
    }

    /**
     * 한 문장: 그 이벤트들 중 내 카메라 것만 골라 최대 수신 시각 → 읽음 지점 이동. 내 것이 하나도 없으면 max 가 NULL 이라
     * 갱신되는 행이 없다(→ false). greatest 는 NULL 을 무시하므로 처음(null)에도 그대로 동작하고, 더 옛 이벤트로 호출해도
     * 지점이 뒤로 가지 않는다 (다른 기기에서 이미 더 뒤까지 본 경우). 두 기기가 동시에 보내면 users 행 잠금으로 차례가
     * 정해지고, 뒤에 오는 쪽은 앞쪽이 커밋한 값과 다시 greatest 를 하므로 큰 쪽이 남는다.
     * 빈 컬렉션이면 조회 없이 false ("in ()" 는 SQL 오류).
     */
    @Override
    public boolean markSeen(long ownerId, Collection<String> eventIds) {
        if (eventIds.isEmpty()) {
            return false;
        }
        return jdbc.sql("""
                        update users set feed_seen_at = greatest(users.feed_seen_at, s.latest)
                        from (select max(e.received_at) as latest from events e
                              where e.event_id in (:ids)
                                and e.camera_id in (select camera_id from cameras where owner_id = :owner)) s
                        where users.id = :owner
                          and s.latest is not null
                        """)
                .param("owner", ownerId)
                .param("ids", eventIds)
                .update() == 1;
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        OffsetDateTime t = rs.getObject(column, OffsetDateTime.class);
        return t == null ? null : t.toInstant();
    }
}
