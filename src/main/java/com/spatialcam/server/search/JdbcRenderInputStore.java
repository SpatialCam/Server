package com.spatialcam.server.search;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import com.spatialcam.server.profile.LocalIdResolution;
import com.spatialcam.server.search.RenderInput.Party;

import lombok.RequiredArgsConstructor;

/**
 * Postgres 구현. 두 문장:
 * <ol>
 *   <li>이벤트 + 주체 이름 + camera_profile_versions.version — 한 문장이라 version 과 주체 이름이 같은 스냅숏이다.</li>
 *   <li>동반 대상(event_participants role = COMPANION) — version 보다 나중에 읽으므로, 그 사이 이름이 바뀌면 version 이
 *       옛 값으로 기록돼 다음 version 비교(6-3)에서 다시 렌더링된다. 반대(이름을 먼저, version 을 나중)면 옛 이름이 새
 *       version 으로 기록돼 영영 안 고쳐진다.</li>
 * </ol>
 * 주체는 피드와 같이 events 의 주체 컬럼으로 푼다(EventFeedStore 와 같은 조각) — 피드 표시와 문장이 어긋나지 않게.
 *
 * <p>payload 는 EventMapper 가 proto JSON(필드명 그대로, enum 이름)으로 저장한다. 서버가 모르는 enum 값은 숫자로 찍히므로
 * 이름과 숫자를 모두 받는다.
 */
@Repository
@RequiredArgsConstructor
public class JdbcRenderInputStore implements RenderInputStore {

    /** 엣지 describe() 가 관측 단절로 닫힌 Loitering ENDED 에만 쓰는 문구 (spatio_temporal_graph.cpp). */
    static final String OBSERVATION_CUT_TAG = "when camera input stopped";

    private static final String EVENT = """
            select e.event_id, e.camera_id, e.type, e.class_id, e.semantic_tag,
                   e.payload ->> 'phase' as phase,
                   e.payload ->> 'dwell_sec' as dwell_sec,
                   e.payload ->> 'end' as transit_end,
                   %1$s as local_id,
                   case when who.deleted then null else who.profile_id end as profile_id,
                   who.name,
                   coalesce(v.version, 0) as profile_version,
                   t.text as tag_override
            from events e
            left join camera_profile_versions v on v.camera_id = e.camera_id
            left join event_tag_overrides t on t.event_id = e.event_id
            %2$s
            where e.event_id in (:ids)
            """.formatted(
                    LocalIdResolution.localId("e.profile_id", "e.class_id"),
                    LocalIdResolution.join("who", "e.camera_id", "e.profile_id", "e.class_id", "e.wall_time"));

    /** 피드 동반 대상과 같은 조각 — 기준 시각은 이벤트 발생 시각, 대상 클래스는 동반 대상 자신의 class_id. */
    private static final String COMPANIONS = """
            select pp.event_id, pp.class_id,
                   %1$s as local_id,
                   case when who.deleted then null else who.profile_id end as profile_id,
                   who.name
            from event_participants pp
            %2$s
            where pp.event_id in (:ids)
              and pp.role = 'COMPANION'
            order by pp.event_id, pp.ordinal
            """.formatted(
                    LocalIdResolution.localId("pp.profile_id", "pp.class_id"),
                    LocalIdResolution.join("who", "pp.camera_id", "pp.profile_id", "pp.class_id", "pp.wall_time"));

    /** 가구 기준 위치(V14) — 관계만, 엣지 순서(ordinal). 박스는 문장에 쓰지 않는다. */
    private static final String PLACES = """
            select event_id, class_id, relation from event_places
            where event_id in (:ids)
            order by event_id, ordinal
            """;

    private final JdbcClient jdbc;

    @Override
    public Optional<RenderInput> load(String eventId) {
        Objects.requireNonNull(eventId, "eventId");
        return Optional.ofNullable(loadAll(List.of(eventId)).get(eventId));
    }

    /**
     * 여러 이벤트를 세 문장으로(이벤트 + 동반 + 가구 위치) — 피드 description 이 페이지마다 쓴다(N+1 없음). 없는 id 는 빠진다.
     * 문장 순서는 {@link #load} 와 같다(version 을 먼저 읽는다 — 클래스 설명).
     */
    @Override
    public Map<String, RenderInput> loadAll(Collection<String> eventIds) {
        if (eventIds.isEmpty()) {
            return Map.of();
        }
        Map<String, EventRow> rows = new LinkedHashMap<>();
        jdbc.sql(EVENT).param("ids", eventIds)
                .query((rs, n) -> rows.put(rs.getString("event_id"), new EventRow(
                        rs.getString("camera_id"),
                        rs.getInt("type"),
                        rs.getString("semantic_tag"),
                        rs.getString("phase"),
                        rs.getString("dwell_sec"),
                        rs.getString("transit_end"),
                        new Party(rs.getInt("class_id"), rs.getString("profile_id"), rs.getString("name"),
                                rs.getString("local_id")),
                        rs.getLong("profile_version"),
                        rs.getString("tag_override"))))
                .list();
        if (rows.isEmpty()) {
            return Map.of();
        }
        Map<String, List<Party>> companions = new LinkedHashMap<>();
        jdbc.sql(COMPANIONS).param("ids", rows.keySet())
                .query((rs, n) -> companions.computeIfAbsent(rs.getString("event_id"), k -> new ArrayList<>())
                        .add(new Party(rs.getInt("class_id"), rs.getString("profile_id"), rs.getString("name"),
                                rs.getString("local_id"))))
                .list();
        Map<String, List<RenderInput.Place>> places = new LinkedHashMap<>();
        jdbc.sql(PLACES).param("ids", rows.keySet())
                .query((rs, n) -> places.computeIfAbsent(rs.getString("event_id"), k -> new ArrayList<>())
                        .add(new RenderInput.Place(rs.getInt("class_id"), rs.getInt("relation"))))
                .list();
        Map<String, RenderInput> out = new LinkedHashMap<>();
        rows.forEach((id, e) -> {
            boolean loitering = e.type() == KoreanSentenceRenderer.TYPE_LOITERING;
            RenderInput.Phase phase = loitering ? phase(e.phase()) : null;
            out.put(id, new RenderInput(id, e.cameraId(), e.type(),
                    phase,
                    loitering ? number(e.dwellSec()) : null,
                    phase == RenderInput.Phase.ENDED && e.tag() != null && e.tag().contains(OBSERVATION_CUT_TAG),
                    e.type() == KoreanSentenceRenderer.TYPE_TRANSIT ? transitEnd(e.transitEnd()) : null,
                    e.subject(), companions.getOrDefault(id, List.of()), e.profileVersion(),
                    places.getOrDefault(id, List.of()), e.tagOverride()));
        });
        return out;
    }

    /** LoiteringPhase: ENDED 만 구분한다. UNSPECIFIED(구 엣지)·모르는 값은 STARTED 로 읽는다(proto 주석). */
    public static RenderInput.Phase phase(String value) {
        return "LOITERING_PHASE_ENDED".equals(value) || "2".equals(value)
                ? RenderInput.Phase.ENDED : RenderInput.Phase.STARTED;
    }

    static RenderInput.TransitEnd transitEnd(String value) {
        if ("TRANSIT_END_SETTLED".equals(value) || "1".equals(value)) {
            return RenderInput.TransitEnd.SETTLED;
        }
        if ("TRANSIT_END_EXITED_FRAME".equals(value) || "2".equals(value)) {
            return RenderInput.TransitEnd.EXITED_FRAME;
        }
        return RenderInput.TransitEnd.UNSPECIFIED;
    }

    /** proto JSON 숫자(또는 "NaN" 등 문자열). 읽을 수 없으면 null — 체류 길이 표현만 빠진다. */
    static Double number(String value) {
        if (value == null) {
            return null;
        }
        try {
            return Double.valueOf(value);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private record EventRow(String cameraId, int type, String tag, String phase, String dwellSec, String transitEnd,
                            Party subject, long profileVersion, String tagOverride) {
    }
}
