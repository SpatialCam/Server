package com.spatialcam.server.event;

import org.springframework.jdbc.core.SqlParameterValue;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.core.support.AbstractSqlTypeValue;
import org.springframework.stereotype.Repository;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Types;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;

/**
 * Postgres 구현. events 1행과 event_participants(주체 + 동반 대상)를 <b>한 문장</b>으로 저장한다:
 * {@code with ins as (insert into events … on conflict do nothing returning …) insert into event_participants select … from ins}.
 *
 * <ul>
 *   <li>원자성: 한 문장은 전부 되거나 전부 안 된다 — 이벤트는 있는데 대상이 없는 반쪽 상태가 없다.</li>
 *   <li>멱등: 중복 event_id 면 ins 가 비어 대상도 0행. 처음 저장이 원자적이었으므로 대상은 이미 다 있다.</li>
 *   <li>커밋: 트랜잭션을 따로 열지 않는다. 단일 문장 + auto-commit 이라 update() 가 반환하면 이미 커밋된 상태 →
 *       EventStore 계약(반환 = 커밋 완료) 충족.</li>
 * </ul>
 * {@code @Transactional} + 두 문장으로 하지 않은 이유: DB 가 응답을 멈추면(socket timeout) 롤백도 같은 끊긴 연결에서 실패하고,
 * Spring 은 원래 예외(일시 장애로 분류되는 DataAccessResourceFailureException) 대신 롤백 예외를 던진다 — 그러면 gRPC
 * 상태가 UNAVAILABLE 이 아니라 UNKNOWN 이 되어 엣지가 정상 이벤트를 dead-letter 로 버린다 (DB 장애 테스트로 확인).
 *
 * <p>주체 행은 방금 들어간 events 행(RETURNING)에서 그대로 만든다 — 같은 값이 두 번 계산되지 않는다. 동반 대상은
 * 컬럼별 배열을 unnest … with ordinality 로 펼친다 (배열 원소에 null 이 있어도 타입이 배열 타입으로 정해진다).
 * <p>가구 위치(event_places, V14)도 같은 문장의 데이터 변경 CTE 로 넣는다 — 본 질의가 읽지 않아도 끝까지 실행되고(Postgres
 * WITH 규칙), events 가 충돌(재전송)하면 ins 가 비어 0행. 원자성·멱등은 대상과 같다.
 */
@Repository
public class JdbcEventStore implements EventStore {

    private static final String INSERT = """
            with ins as (
                insert into events (event_id, camera_id, type, track_id, class_id,
                                    box_x, box_y, box_w, box_h,
                                    frame_width, frame_height,
                                    semantic_tag, profile_id, profile_known,
                                    payload, wall_time, raw, judged_wall_ms)
                values (:eventId, :cameraId, :type, :trackId, :classId,
                    :boxX, :boxY, :boxW, :boxH,
                    :frameWidth, :frameHeight,
                    :semanticTag, :profileId, :profileKnown,
                    cast(:payload as jsonb), :wallTime, :raw, :judgedWallMs)
                on conflict (event_id) do nothing
                returning event_id, camera_id, wall_time, track_id, class_id,
                          box_x, box_y, box_w, box_h, profile_id, profile_known
            ),
            pl as (
                insert into event_places (event_id, ordinal, class_id, relation, box_x, box_y, box_w, box_h)
                select ins.event_id, p.ordinal - 1, p.class_id, p.relation, p.box_x, p.box_y, p.box_w, p.box_h
                from ins cross join unnest(cast(:pClass as int[]), cast(:pRelation as int[]),
                                           cast(:pBoxX as int[]), cast(:pBoxY as int[]),
                                           cast(:pBoxW as int[]), cast(:pBoxH as int[]))
                     with ordinality as p(class_id, relation, box_x, box_y, box_w, box_h, ordinal)
            )
            insert into event_participants (event_id, ordinal, role, camera_id, wall_time, track_id, class_id,
                                            box_x, box_y, box_w, box_h, profile_id, profile_known)
            select event_id, 0, 'SUBJECT', camera_id, wall_time, track_id, class_id,
                   box_x, box_y, box_w, box_h, profile_id, profile_known
            from ins
            union all
            select ins.event_id, c.ordinal, 'COMPANION', ins.camera_id, ins.wall_time, c.track_id, c.class_id,
                   c.box_x, c.box_y, c.box_w, c.box_h, c.profile_id, c.profile_known
            from ins cross join unnest(cast(:cTrack as int[]), cast(:cClass as int[]),
                                       cast(:cBoxX as int[]), cast(:cBoxY as int[]),
                                       cast(:cBoxW as int[]), cast(:cBoxH as int[]),
                                       cast(:cProfile as text[]), cast(:cKnown as boolean[]))
                 with ordinality as c(track_id, class_id, box_x, box_y, box_w, box_h, profile_id, profile_known, ordinal)
            """;

    private final JdbcClient jdbc;

    public JdbcEventStore(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public boolean saveIfAbsent(EventRecord e) {
        int[] box = e.box();
        List<EventRecord.Participant> c = e.present();
        List<EventRecord.Place> pl = e.places();
        int rows = jdbc.sql(INSERT)
                .param("eventId", e.eventId())
                .param("cameraId", e.cameraId())
                .param("type", e.type())
                .param("trackId", e.trackId())
                .param("classId", e.classId())
                // null 가능 파라미터는 SQL 타입을 명시 (드라이버의 null 타입 추론에 기대지 않음)
                .param("boxX", box == null ? null : box[0], Types.INTEGER)
                .param("boxY", box == null ? null : box[1], Types.INTEGER)
                .param("boxW", box == null ? null : box[2], Types.INTEGER)
                .param("boxH", box == null ? null : box[3], Types.INTEGER)
                .param("frameWidth", e.frameWidth(), Types.INTEGER)
                .param("frameHeight", e.frameHeight(), Types.INTEGER)
                .param("semanticTag", e.semanticTag(), Types.VARCHAR)
                .param("profileId", e.profileId(), Types.VARCHAR)
                .param("profileKnown", e.profileKnown())
                .param("payload", e.payloadJson(), Types.VARCHAR)
                .param("wallTime", OffsetDateTime.ofInstant(e.wallTime(), ZoneOffset.UTC),
                        Types.TIMESTAMP_WITH_TIMEZONE)
                .param("raw", e.raw(), Types.BINARY)
                .param("judgedWallMs", e.judgedWallMs(), Types.BIGINT)
                .param("cTrack", array("int4", c.stream().map(p -> p.trackId()).toArray(Integer[]::new)))
                .param("cClass", array("int4", c.stream().map(p -> p.classId()).toArray(Integer[]::new)))
                .param("cBoxX", array("int4", boxColumn(c, 0)))
                .param("cBoxY", array("int4", boxColumn(c, 1)))
                .param("cBoxW", array("int4", boxColumn(c, 2)))
                .param("cBoxH", array("int4", boxColumn(c, 3)))
                .param("cProfile", array("text", c.stream().map(p -> p.profileId()).toArray(String[]::new)))
                .param("cKnown", array("bool", c.stream().map(p -> p.profileKnown()).toArray(Boolean[]::new)))
                .param("pClass", array("int4", pl.stream().map(p -> p.classId()).toArray(Integer[]::new)))
                .param("pRelation", array("int4", pl.stream().map(p -> p.relation()).toArray(Integer[]::new)))
                .param("pBoxX", array("int4", placeBoxColumn(pl, 0)))
                .param("pBoxY", array("int4", placeBoxColumn(pl, 1)))
                .param("pBoxW", array("int4", placeBoxColumn(pl, 2)))
                .param("pBoxH", array("int4", placeBoxColumn(pl, 3)))
                .update();
        // 대상 행 수 = 주체 1 + 동반 n. 0 이면 events 가 충돌(중복 재전송)해 아무것도 안 들어갔다.
        return rows > 0;
    }

    @Override
    public java.util.Optional<String> cameraOf(String eventId) {
        return jdbc.sql("select camera_id from events where event_id = :id")
                .param("id", eventId)
                .query(String.class)
                .optional();
    }

        /** box 의 i 번째 값(x, y, w, h) 열. box 미설정이면 null 원소. */
    private static Integer[] boxColumn(List<EventRecord.Participant> companions, int i) {
        return companions.stream().map(p -> p.box() == null ? null : p.box()[i]).toArray(Integer[]::new);
    }

    /** 가구 박스의 i 번째 값 열. 박스가 없으면 null 원소. */
    private static Integer[] placeBoxColumn(List<EventRecord.Place> places, int i) {
        return places.stream().map(p -> p.box() == null ? null : p.box()[i]).toArray(Integer[]::new);
    }

    /** 동반 대상의 한 컬럼 → Postgres 배열 (JDBC 표준 createArrayOf, JdbcProfileStore 와 같은 방식). 비어도 '{}'. */
    private static SqlParameterValue array(String pgType, Object[] values) {
        return new SqlParameterValue(Types.ARRAY, new AbstractSqlTypeValue() {
            @Override
            protected Object createTypeValue(Connection con, int sqlType, String typeName) throws SQLException {
                return con.createArrayOf(pgType, values);
            }
        });
    }
}
