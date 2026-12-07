package com.spatialcam.server.event;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import com.spatialcam.server.clip.ClipLinks;
import com.spatialcam.server.profile.LocalIdResolution;

@Repository
public class JdbcEventFeedStore implements EventFeedStore {

    /**
     * 삭제된 사람의 정체성 이벤트는 피드·안 읽음 수·읽음 표시에서 뺀다(사용자 결정 2026-12-01): UNKNOWN_DETECTED(type 4)이고
     * 그 감지가 삭제된 프로필에 묶였으면 제외. 사람을 등록하려고 남긴 기록이라 사람을 지우면 남길 이유가 없고, 얼굴 사진은
     * 이미 지워졌다(DetectionEraser) — 사진 없는 "처음 보는 사람" 카드가 남지 않게. 이벤트 행은 남는다(조회 조건일 뿐).
     * 다른 종류 이벤트(넘어짐 등)는 그대로 — 이름만 빠진다. 감지 행의 카메라 조건은 사진 join 과 같은 심층 방어. 별칭 e = events.
     */
    public static final String NOT_AN_ERASED_PERSON = """
            not (e.type = 4 and exists (
                    select 1 from unknowns du
                    join profiles dp on dp.profile_id = du.profile_id
                    where du.event_id = e.event_id and du.camera_id = e.camera_id and dp.deleted))""";

    /**
     * 사람 이름은 {@link LocalIdResolution} 의 공통 규칙으로 푼다 — 기준 시각은 이벤트 발생 시각(wall_time), 대상 클래스는
     * 이벤트 주체의 class_id(사람이 아니면 풀지 않고 localId 도 내보내지 않는다). 그래서 등록 전에 찍힌 이벤트도 이름으로
     * 보이고, 엣지가 크래시 후 번호를 재사용해도 재사용 전 이벤트는 예전 사람 이름을 유지한다.
     * 소유 범위는 4d-1c 와 같은 서브쿼리 — 남의 카메라 이벤트는 결과에 없다.
     * unread: 읽음 지점(users.feed_seen_at)과 <b>서버 수신 시각</b>을 비교한다 (V7 주석 — 늦게 도착한 옛 이벤트도 안 읽음).
     * 지점은 클라이언트가 보여 준 항목들의 최대 수신 시각까지 간다 ({@link #markSeen}).
     * 사진(snapshot_key): UNKNOWN_DETECTED(type 4)이고 같은 카메라의 감지 행이 사진을 저장했을 때만 — 카메라 조건은 심층 방어
     * (event_id 는 엣지가 정하는 문자열이라 다른 카메라 행과 겹쳐도 남의 사진이 붙지 않게).
     * 삭제된 사람의 UNKNOWN_DETECTED 는 피드에 없다({@link #NOT_AN_ERASED_PERSON}).
     * 클립: 이벤트 자신의 클립, 없으면 그 이벤트를 연결한(합친) 클립({@link ClipLinks}) — 연결된 이벤트는 event_time 이 자기
     * 발생 시각(재생 위치 = 그 이벤트 − 클립 시작)이고 대표 프레임(keyframe)이 없다.
     * 체류 카드 접기({@link EventFolds}, %7$s·%8$s 자리)는 설정으로 끌 수 있어 문장을 생성자에서 조립한다({@link #feedSql}).
     * %4$s(from)·%9$s(where) 는 행을 고르는 자리 — 접기를 끄면 이전 문장 그대로(from events e … where {@link #SCOPE}), 켜면
     * {@link #PAGE_FIRST}.
     */
    private static final String FEED_TEMPLATE = """
            select e.event_id, e.camera_id, e.type, e.class_id, e.wall_time,
                   %1$s as local_id,
                   who.name as person_name,
                   c.object_key, c.content_type, c.start_time, c.end_time, c.event_time, c.keyframe_key,
                   e.payload ->> 'phase' as phase, e.payload ->> 'dwell_sec' as dwell_sec,
                   u.snapshot_key,
                   (me.feed_seen_at is null or e.received_at > me.feed_seen_at) as unread,
                   %7$s
            from %4$s
            join users me on me.id = :owner
            %2$s
            %3$s
            %5$s
            %6$s
            %8$s
            left join unknowns u on u.event_id = e.event_id and u.camera_id = e.camera_id
                                 and e.type = 4 and u.snapshot_status = 'stored'
            %9$s
            order by e.wall_time desc, e.event_id desc
            limit :limit
            """;

    /** 행 고르기: 소유 범위 + 삭제된 사람 조건 + 목록 조건(%s 자리 — 접기·커서·사람·id, 호출마다 채운다). 별칭 e = events. */
    private static final String SCOPE = """
            e.camera_id in (select camera_id from cameras where owner_id = :owner)
              and %s
            %%s""".formatted(NOT_AN_ERASED_PERSON);

    /**
     * 체류 접기를 켠 문장의 행 고르기 — 조건·정렬·limit 으로 한 페이지의 이벤트를 <b>먼저</b> 고르고, 이름·클립·접기 lateral 은 그
     * 행들(최대 limit)에만 붙인다. 결과는 이전 모양(lateral 뒤 where·limit)과 같다: 조건(%s 자리 포함)은 e 와 파라미터만 보고, 바깥
     * join 은 사용자 행 하나와 left join 뿐이라 행을 늘리거나 줄이지 않는다 — 목록 조건에 바깥 별칭을 쓰지 말 것. 이유(12-08 VM
     * EXPLAIN, 이벤트 5.5k): 이전 모양은 planner 가 lateral 을 정렬·limit 앞의 모든 후보 행에 돌리는데, 체류 lateral 3개가 더해지면
     * 첫 페이지 1.5 s → 9.2 s 였다(socketTimeout 10 s). 이 모양으로 0.19 s(이전 문장 1.5 s 보다 빠르다).
     */
    private static final String PAGE_FIRST = """
            (select e.* from events e
             where %s
             order by e.wall_time desc, e.event_id desc
             limit :limit) e""".formatted(SCOPE);

    /** 접기 열 — 체류 접기가 켜져 있으면 ENDED 가 STARTED 의 arrivedVia 를 물려받고, 접힌 STARTED 는 ENDED 를 foldedInto 로 싣는다. */
    private static final String FOLD_COLUMNS = """
            coalesce(arrived.via_id, arrived_stay.via_id) as via_id,
                   coalesce(arrived.via_time, arrived_stay.via_time) as via_time,
                   coalesce(folded.into_id, stay_end.end_id) as into_id,
                   stay.stay_start_id, stay.stay_start_time""";

    /** 체류 접기를 끈 문장(이 기능 이전과 같은 조회) — 새 열은 타입만 맞춘 null. */
    private static final String FOLD_COLUMNS_WITHOUT_STAYS = """
            arrived.via_id, arrived.via_time, folded.into_id,
                   null::text as stay_start_id, null::timestamptz as stay_start_time""";

    private static String feedSql(boolean foldStays) {
        return FEED_TEMPLATE.formatted(
                LocalIdResolution.localId("e.profile_id", "e.class_id"),
                LocalIdResolution.join("who", "e.camera_id", "e.profile_id", "e.class_id", "e.wall_time"),
                ClipLinks.leftJoin("c", "e.event_id", "e.camera_id", "e.wall_time"),
                foldStays ? PAGE_FIRST : "events e",
                EventFolds.arrivedVia("e"),
                EventFolds.foldedInto("e"),
                foldStays ? FOLD_COLUMNS : FOLD_COLUMNS_WITHOUT_STAYS,
                foldStays ? EventFolds.stayStart("e") + "\n" + EventFolds.arrivedViaStay("e", "stay.stay_start_id") + "\n"
                        + EventFolds.stayEnd("e")
                        : "",
                foldStays ? "" : "where " + SCOPE);
    }

    private static final String PERSON_ON = "and exists (select 1 %s and pp.event_id = %s.event_id)";

    private final JdbcClient jdbc;
    /** 체류 카드 접기 스위치(spatialcam.feed.fold-stays) — false 면 이 클래스의 모든 문장이 접기 이전과 같다. */
    private final boolean foldStays;
    private final String feed;
    /**
     * 피드에서 접힌 행을 뺀다({@link EventFolds}: STARTED 로 접힌 SETTLED, 그리고 ENDED 로 접힌 같은 체류의 STARTED) — SQL 단계(limit
     * 앞)라 limit·커서 페이지가 일정하다. id 조회(byIds: 단건·검색 표시)에는 걸지 않는다: arrivedVia·stayStart 링크로 접힌 이벤트를 열 수
     * 있어야 하고, 검색은 자기 규칙으로 접는다.
     */
    private final String notFolded;
    /**
     * 사람별 목록의 접기: 접는 쪽(STARTED / ENDED)도 같은 사람 조건을 만족할 때만(검토 S-1) — 아니면 접히는 쪽을 그 사람 목록에 남긴다
     * (둘 다 사라지지 않게).
     * <p>알려진 한계(검토 N2, 고치지 않음): SETTLED·ENDED 는 그 사람이고 STARTED 만 다른 사람이면 SETTLED 카드가 남고, ENDED 도 같은
     * SETTLED 를 arrivedVia 로 싣는다(대시보드 hideFolded 가 그 SETTLED 를 숨겨 그 페이지가 한 장 짧아진다 — 반복은 없다). SETTLED 를
     * 접는 조건을 더하면 결과는 맞지만 추정 비용이 커져 JIT inlining 이 붙어, 이벤트 9.3만에서 사람별 첫 페이지가 1.2 s → 3.6 s 가
     * 됐다(JIT 를 끄면 1.1 s 로 같다, 12-08 VM EXPLAIN). StayFoldTests 가 지금 동작을 고정한다.
     */
    private final String notFoldedForPerson;

    public JdbcEventFeedStore(JdbcClient jdbc, @Value("${spatialcam.feed.fold-stays:true}") boolean foldStays) {
        this.jdbc = jdbc;
        this.foldStays = foldStays;
        this.feed = feedSql(foldStays);
        String person = LocalIdResolution.personRows();
        this.notFolded = " and " + EventFolds.notFolded("e")
                + (foldStays ? " and " + EventFolds.notStayFolded("e") : "") + " ";
        this.notFoldedForPerson = " and " + EventFolds.notFolded("e", PERSON_ON.formatted(person, "fold_into"))
                + (foldStays ? " and " + EventFolds.notStayFoldedForPerson("e", PERSON_ON.formatted(person, "stay_into")) : "")
                + " ";
    }

    @Override
    public List<FeedRow> recent(long ownerId, Cursor cursor, int limit) {
        return listed(rows(page(notFolded, cursor).param("owner", ownerId).param("limit", limit)));
    }

    /**
     * 커서 유무·종류로 문장을 나눈다 — ":before is null or ..." 은 타입 없는 null 파라미터라 Postgres 가 타입을 못 정한다.
     * 복합 커서는 행 비교 (wall_time, event_id) &lt; (:before, :beforeId) — 정렬과 같은 순서(event_id 는 text, 정렬과 같은 collation).
     */
    private JdbcClient.StatementSpec page(String filter, Cursor cursor) {
        if (cursor == null) {
            return jdbc.sql(feed.formatted(filter));
        }
        OffsetDateTime before = OffsetDateTime.ofInstant(cursor.before(), ZoneOffset.UTC);
        if (cursor.beforeId() == null) {                                       // 이전 계약(before 만)
            return jdbc.sql(feed.formatted(filter + " and e.wall_time < :before"))
                    .param("before", before, Types.TIMESTAMP_WITH_TIMEZONE);
        }
        return jdbc.sql(feed.formatted(filter + " and (e.wall_time, e.event_id) < (:before, :beforeId)"))
                .param("before", before, Types.TIMESTAMP_WITH_TIMEZONE)
                .param("beforeId", cursor.beforeId());
    }

    /**
     * 사람별 이벤트 목록의 추가 조건(피드 문장의 %%s 자리). 종류 1·2·3 = proto LOITERING / FALL / TRANSIT — 검색 대상과 같다
     * (UNKNOWN_DETECTED 는 그 사람을 등록하려고 남긴 "등록되지 않은 사람" 기록이라 그 사람의 목록에 넣지 않는다).
     * 사람 판정은 검색의 사람 조건과 같은 조각 — :cameras 는 그 프로필의 카메라 하나, :pids 는 그 프로필 하나.
     * e.camera_id 조건은 결과를 바꾸지 않는다(참여 행이 같은 카메라로 묶여 있다) — 내 다른 카메라 이벤트까지 exists 를 확인하지
     * 않게 바깥 행을 먼저 줄인다.
     */
    private static final String WITH_PERSON = """
            and e.type in (1, 2, 3)
            and e.camera_id in (:cameras)
            and exists (select 1 %s and pp.event_id = e.event_id)
            """.formatted(LocalIdResolution.personRows());

    @Override
    public Optional<String> liveProfileCamera(long ownerId, String profileId) {
        return jdbc.sql("""
                        select p.camera_id from profiles p
                        join cameras c on c.camera_id = p.camera_id
                        where p.profile_id = :id and c.owner_id = :owner and not p.deleted
                        """)
                .param("id", profileId)
                .param("owner", ownerId)
                .query(String.class)
                .optional();
    }

    @Override
    public List<FeedRow> recentWithPerson(long ownerId, String cameraId, String profileId, Cursor cursor, int limit) {
        return listed(rows(page(WITH_PERSON + notFoldedForPerson, cursor).param("owner", ownerId)
                .param("cameras", List.of(cameraId))
                .param("pids", List.of(profileId))
                .param("limit", limit)));
    }

    @Override
    public List<FeedRow> byIds(long ownerId, Collection<String> eventIds) {
        if (eventIds.isEmpty()) {
            return List.of();
        }
        // 피드와 같은 문장(소유 범위·이름 규칙·클립 링크·unread)에 id 조건만 더한다
        return rows(jdbc.sql(feed.formatted("and e.event_id in (:ids)"))
                .param("ids", eventIds)
                .param("owner", ownerId)
                .param("limit", eventIds.size()));
    }

    /** payload dwell_sec(JSON 숫자 → 문자열). 없거나 숫자가 아니거나 음수면 null(검토 N-5 — 엣지 이상값을 화면에 내지 않는다). */
    public static Double dwellSec(String value) {
        if (value == null) {
            return null;
        }
        try {
            double d = Double.parseDouble(value);
            return Double.isFinite(d) && d >= 0 ? d : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /**
     * 목록(피드·사람별)에 보이는 행은 그 목록 기준으로 접히지 않은 것이므로 foldedInto 는 언제나 null(검토 후속 1 — 사람별 목록의
     * 혼합 쌍 SETTLED 가 남의 STARTED id 를 싣고 나가, 화면이 foldedInto 로 숨기면 S-1 이 다시 생기던 것). 단건 조회·검색만 값을 싣는다.
     * 체류 접기도 같다 — ENDED 가 그 사람 목록에 없어 남은 STARTED 가 ENDED id 를 싣고 나가지 않는다.
     */
    private static List<FeedRow> listed(List<FeedRow> rows) {
        return rows.stream().map(r -> r.foldedInto() == null ? r : new FeedRow(r.eventId(), r.cameraId(), r.type(),
                r.classId(), r.occurredAt(), r.localId(), r.personName(), r.clipKey(), r.clipContentType(),
                r.clipStartTime(), r.clipEndTime(), r.clipEventTime(), r.keyframeKey(), r.snapshotKey(), r.unread(),
                r.phase(), r.dwellSec(), r.arrivedViaId(), r.arrivedViaTime(), null, r.stayStartId(), r.stayStartTime()))
                .toList();
    }

    private List<FeedRow> rows(JdbcClient.StatementSpec sql) {
        return sql.query((rs, n) -> new FeedRow(
                        rs.getString("event_id"),
                        rs.getString("camera_id"),
                        rs.getInt("type"),
                        rs.getInt("class_id"),
                        instant(rs, "wall_time"),
                        rs.getString("local_id"),
                        rs.getString("person_name"),
                        rs.getString("object_key"),
                        rs.getString("content_type"),
                        instant(rs, "start_time"),
                        instant(rs, "end_time"),
                        instant(rs, "event_time"),
                        rs.getString("keyframe_key"),
                        rs.getString("snapshot_key"),
                        rs.getBoolean("unread"),
                        rs.getString("phase"),
                        dwellSec(rs.getString("dwell_sec")),
                        rs.getString("via_id"),
                        instant(rs, "via_time"),
                        rs.getString("into_id"),
                        rs.getString("stay_start_id"),
                        instant(rs, "stay_start_time")))
                .list();
    }

    /**
     * 페이지의 이벤트 id 로 한 번에. 이름은 피드 주체와 같은 조각({@link LocalIdResolution}) — 기준 시각은 그 이벤트의
     * 발생 시각(event_participants.wall_time = events.wall_time), 대상 클래스는 동반 대상 자신의 class_id.
     * 소유 범위는 event_participants.camera_id 로 직접 건다(V9 가 복사해 둔 이유).
     */
    private static final String COMPANIONS = """
            select pp.event_id, pp.class_id,
                   %1$s as local_id,
                   case when who.deleted then null else who.profile_id end as profile_id,
                   who.name
            from event_participants pp
            %2$s
            where pp.event_id in (:ids)
              and pp.role = 'COMPANION'
              and pp.camera_id in (select camera_id from cameras where owner_id = :owner)
            order by pp.event_id, pp.ordinal
            """.formatted(
                    LocalIdResolution.localId("pp.profile_id", "pp.class_id"),
                    LocalIdResolution.join("who", "pp.camera_id", "pp.profile_id", "pp.class_id", "pp.wall_time"));

    private static final String FOLDS = """
            select s.event_id from events f join events s on %1$s
            where f.event_id = :id and f.camera_id = :camera
            order by %2$s, s.event_id
            """;

    private static final String FOLDED_INTO = """
            select f.event_id from events s join events f on %1$s
            where s.event_id = :id and s.camera_id = :camera
            order by %2$s, f.event_id
            limit 1
            """;

    /** 이 ENDED(:id)로 접히는 같은 체류의 STARTED 들, 발생 순. */
    private static final String STAY_FOLDS = """
            select st.event_id from events en join events st on %s
            where en.event_id = :id and en.camera_id = :camera
            order by st.wall_time, st.event_id
            """.formatted(EventFolds.stayPair("st", "en"));

    /** 이 STARTED(:id)를 접는 ENDED(이미 도착해 있을 때 — 늦게 온 STARTED). 피드 문장의 foldedInto 와 같은 순서. */
    private static final String STAY_FOLDED_INTO = """
            select en.event_id from events st join events en on %s
            where st.event_id = :id and st.camera_id = :camera
            order by en.wall_time, en.event_id
            limit 1
            """.formatted(EventFolds.stayPair("st", "en"));

    @Override
    public Folds foldsOf(String cameraId, String eventId) {
        List<String> folds = jdbc.sql(FOLDS.formatted(EventFolds.pair("s", "f"), EventFolds.judgedMs("s")))
                .param("id", eventId).param("camera", cameraId).query(String.class).list();
        String into = jdbc.sql(FOLDED_INTO.formatted(EventFolds.pair("s", "f"), EventFolds.judgedMs("f")))
                .param("id", eventId).param("camera", cameraId).query(String.class).optional().orElse(null);
        if (foldStays) {
            // 한 이벤트는 STARTED 이거나 ENDED 라 SETTLED 접기(STARTED 만 folds 를 가짐)와 겹쳐도 목록을 잇기만 하면 된다
            List<String> stays = jdbc.sql(STAY_FOLDS).param("id", eventId).param("camera", cameraId)
                    .query(String.class).list();
            if (!stays.isEmpty()) {
                folds = new ArrayList<>(folds);
                folds.addAll(stays);
            }
            if (into == null) {
                into = stayEndOf(cameraId, eventId).orElse(null);
            }
        }
        return folds.isEmpty() && into == null ? Folds.NONE : new Folds(folds, into);
    }

    @Override
    public Optional<String> stayEndOf(String cameraId, String startedId) {
        if (!foldStays) {
            return Optional.empty();
        }
        return jdbc.sql(STAY_FOLDED_INTO).param("id", startedId).param("camera", cameraId).query(String.class).optional();
    }

    @Override
    public Map<String, List<CompanionRow>> companions(long ownerId, Collection<String> eventIds) {
        Map<String, List<CompanionRow>> byEvent = new HashMap<>();
        if (eventIds.isEmpty()) {
            return byEvent;
        }
        jdbc.sql(COMPANIONS)
                .param("ids", eventIds)
                .param("owner", ownerId)
                .query(rs -> {
                    byEvent.computeIfAbsent(rs.getString("event_id"), k -> new ArrayList<>()).add(new CompanionRow(
                            rs.getInt("class_id"), rs.getString("local_id"),
                            rs.getString("profile_id"), rs.getString("name")));
                });
        return byEvent;
    }

    @Override
    public long unreadCount(long ownerId) {
        return jdbc.sql("""
                        select count(*) from events e
                        join users me on me.id = :owner
                        where e.camera_id in (select camera_id from cameras where owner_id = :owner)
                          and (me.feed_seen_at is null or e.received_at > me.feed_seen_at)
                          and %s
                          %s
                        """.formatted(NOT_AN_ERASED_PERSON, notFolded))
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
                                and e.camera_id in (select camera_id from cameras where owner_id = :owner)
                                and %s) s
                        where users.id = :owner
                          and s.latest is not null
                        """.formatted(NOT_AN_ERASED_PERSON))
                .param("owner", ownerId)
                .param("ids", eventIds)
                .update() == 1;
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        OffsetDateTime t = rs.getObject(column, OffsetDateTime.class);
        return t == null ? null : t.toInstant();
    }
}
