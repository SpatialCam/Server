package com.spatialcam.server.search;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Types;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

import com.spatialcam.edge.event.v1.EventDTO;
import com.spatialcam.edge.event.v1.EventType;
import com.spatialcam.edge.event.v1.FallData;
import com.spatialcam.edge.event.v1.LoiteringData;
import com.spatialcam.edge.event.v1.LoiteringPhase;
import com.spatialcam.edge.event.v1.SceneObject;
import com.spatialcam.edge.event.v1.TransitData;
import com.spatialcam.edge.event.v1.TransitEnd;
import com.spatialcam.server.TestcontainersConfiguration;
import com.spatialcam.server.event.EventMapper;
import com.spatialcam.server.event.EventStore;
import com.spatialcam.server.search.RenderInput.Party;
import com.spatialcam.server.search.RenderInput.Phase;

/**
 * 렌더링 입력 SQL: 이벤트는 실제 수신 경로(EventMapper → EventStore)로 넣어 payload JSON·participants 가 운영과 같다.
 * 프로필·감지(unknowns)는 SQL 로 직접 — 이름 해석 규칙(as-of +5 s, 사람만, 삭제 = 이름 없음)은 피드와 같은 조각이다.
 * 카메라가 테스트마다 새것이고 load 는 이벤트 id 로만 읽으므로 다른 테스트 데이터와 섞이지 않는다. 이름은 예시 이름.
 */
@Import(TestcontainersConfiguration.class)
@SpringBootTest(properties = "spring.grpc.server.port=0")
class RenderInputStoreTests {

    @Autowired
    JdbcClient jdbc;

    @Autowired
    EventStore events;

    @Autowired
    RenderInputStore store;

    @Autowired
    KoreanSentenceRenderer renderer;

    String camera;
    Instant base;

    @BeforeEach
    void setUp() {
        camera = "cam-r-" + UUID.randomUUID();
        base = Instant.now().truncatedTo(ChronoUnit.MILLIS);
    }

    @Test
    void subjectAndCompanionsAreResolvedWithTheFeedRules() {
        String mom = profile("엄마", false);
        detection("unknown-1", base.minusSeconds(100), mom);
        String dad = profile("아빠", false);
        String id = save(fall(base, 0, "unknown-1")
                .addPresent(companion(11, 16, "unknown-1"))   // 개 — 사람 id 가 실려 와도 무시
                .addPresent(companion(12, 0, "unknown-2"))    // 이름 없는 사람
                .addPresent(companion(13, 0, ""))             // Re-ID 해석 전
                .addPresent(companion(14, 0, dad)));          // 서버 id 로 직접 (5단계 이후)

        RenderInput in = store.load(id).orElseThrow();

        assertThat(in.cameraId()).isEqualTo(camera);
        assertThat(in.type()).isEqualTo(2);
        assertThat(in.subject()).isEqualTo(new Party(0, mom, "엄마", "unknown-1"));
        assertThat(in.companions()).containsExactly(
                new Party(16, null, null, null),
                new Party(0, null, null, "unknown-2"),
                new Party(0, null, null, null),
                new Party(0, dad, "아빠", dad));
        assertThat(renderer.render(in).sentence())
                .isEqualTo("엄마가 넘어졌다. 아빠, 등록되지 않은 사람, 사람, 강아지가 함께 있었다.");
    }

    @Test
    void namesAreResolvedAsOfTheEventTimeAcrossANumberReuse() {
        String mom = profile("엄마", false);
        detection("unknown-5", base.minusSeconds(100), mom);
        String before = save(fall(base.minusSeconds(50), 0, "unknown-5"));
        detection("unknown-5", base.minusSeconds(10), null);              // 크래시 후 재사용: 새 사람
        String after = save(fall(base, 0, "unknown-5")
                .addPresent(companion(11, 0, "unknown-5")));

        assertThat(store.load(before).orElseThrow().subject().name()).isEqualTo("엄마");
        RenderInput late = store.load(after).orElseThrow();
        assertThat(late.subject()).isEqualTo(new Party(0, null, null, "unknown-5"));
        assertThat(late.companions()).containsExactly(new Party(0, null, null, "unknown-5"));
    }

    @Test
    void detectionStampedJustAfterTheEventStillResolves() {
        String mom = profile("엄마", false);
        String id = save(fall(base, 0, "unknown-6"));
        detection("unknown-6", base.plusMillis(1), mom);                  // 같은 프레임, 1 ms 늦게 찍힘 (여유 5 s)

        assertThat(store.load(id).orElseThrow().subject().name()).isEqualTo("엄마");
    }

    @Test
    void nonPersonSubjectIsNeverNamed() {
        String mom = profile("엄마", false);
        detection("unknown-7", base.minusSeconds(100), mom);
        String id = save(fall(base, 16, "unknown-7"));                    // 구 엣지: 개 이벤트에 사람 id

        RenderInput in = store.load(id).orElseThrow();
        assertThat(in.subject()).isEqualTo(new Party(16, null, null, null));
        assertThat(renderer.render(in).sentence()).isEqualTo("강아지가 넘어졌다.");
    }

    @Test
    void deletedProfileGivesNoName() {
        String gone = profile("할머니", true);
        detection("unknown-8", base.minusSeconds(100), gone);
        String byAlias = save(fall(base, 0, "unknown-8"));
        String byServerId = save(fall(base, 0, gone));

        assertThat(store.load(byAlias).orElseThrow().subject()).isEqualTo(new Party(0, null, null, "unknown-8"));
        RenderInput direct = store.load(byServerId).orElseThrow();
        assertThat(direct.subject().name()).isNull();
        assertThat(direct.subject().profileId()).isNull();
        assertThat(renderer.render(direct).sentence()).isEqualTo("등록되지 않은 사람이 넘어졌다.");
    }

    @Test
    void loiteringPayloadAndTheObservationCutTag() {
        String cut = save(loitering(base, LoiteringPhase.LOITERING_PHASE_ENDED, 912.5,
                "track 3 (class 0) was loitering 912.5s+ when camera input stopped, at (1.0, 2.0)px"));
        String left = save(loitering(base, LoiteringPhase.LOITERING_PHASE_ENDED, 45.0,
                "track 3 (class 0) left after loitering 45.0s at (1.0, 2.0)px"));
        String legacy = save(loitering(base, LoiteringPhase.LOITERING_PHASE_UNSPECIFIED, 12.0,
                "track 3 (class 0) loitered 12.0s at (1.0, 2.0)px"));

        RenderInput c = store.load(cut).orElseThrow();
        assertThat(c.phase()).isEqualTo(Phase.ENDED);
        assertThat(c.observationCut()).isTrue();
        assertThat(c.dwellSec()).isEqualTo(912.5);
        assertThat(renderer.render(c).sentence()).isEqualTo("사람이 카메라가 끊길 때까지 한자리에 머물러 있었다.");

        RenderInput l = store.load(left).orElseThrow();
        assertThat(l.observationCut()).isFalse();
        assertThat(renderer.render(l).sentence()).isEqualTo("사람이 한동안 머문 뒤 자리를 떠났다.");

        assertThat(store.load(legacy).orElseThrow().phase()).isEqualTo(Phase.STARTED);   // 구 엣지 UNSPECIFIED
    }

    @Test
    void transitAndFallPayloads() {
        String exited = save(base(EventType.EVENT_TYPE_TRANSIT, base, 0, "")
                .setTransit(TransitData.newBuilder().setEnd(TransitEnd.TRANSIT_END_EXITED_FRAME)));
        String fall = save(fall(base, 0, ""));

        RenderInput t = store.load(exited).orElseThrow();
        assertThat(t.transitEnd()).isEqualTo(RenderInput.TransitEnd.EXITED_FRAME);
        assertThat(t.phase()).isNull();
        assertThat(renderer.render(t).sentence()).isEqualTo("사람이 이동해 화면 밖으로 나갔다.");

        RenderInput f = store.load(fall).orElseThrow();
        assertThat(f.phase()).isNull();
        assertThat(f.dwellSec()).isNull();
        assertThat(f.transitEnd()).isNull();
    }

    @Test
    void profileVersionComesWithTheInput() {
        String id = save(fall(base, 0, ""));
        assertThat(store.load(id).orElseThrow().profileVersion()).isZero();   // 아직 프로필 변경이 없던 카메라

        jdbc.sql("insert into camera_profile_versions (camera_id, version) values (:camera, 7)")
                .param("camera", camera).update();
        assertThat(store.load(id).orElseThrow().profileVersion()).isEqualTo(7);
    }

    /** 가구 위치(V14)는 관계만, 엣지 순서로. 여러 이벤트를 한 번에 읽어도 한 건씩과 같다. */
    @Test
    void placesAreLoadedInEdgeOrderAndManyEventsLoadAtOnce() {
        String a = save(fall(Instant.parse("2026-11-24T10:00:00Z"), 0, "").addPlaces(
                com.spatialcam.edge.event.v1.PlaceObject.newBuilder().setClassId(62)
                        .setRelation(com.spatialcam.edge.event.v1.PlaceRelation.PLACE_RELATION_IN_FRONT))
                .addPlaces(com.spatialcam.edge.event.v1.PlaceObject.newBuilder().setClassId(57)
                        .setRelation(com.spatialcam.edge.event.v1.PlaceRelation.PLACE_RELATION_ON)));
        String b = save(fall(Instant.parse("2026-11-24T11:00:00Z"), 0, "").addPresent(companion(4, 16, "")));

        assertThat(store.load(a).orElseThrow().places())
                .containsExactly(new RenderInput.Place(62, 2), new RenderInput.Place(57, 1));
        java.util.Map<String, RenderInput> both = store.loadAll(java.util.List.of(a, b, "no-such-event"));
        assertThat(both).containsOnlyKeys(a, b);
        assertThat(both.get(a).places()).hasSize(2);
        assertThat(both.get(b).places()).isEmpty();
        assertThat(both.get(b).companions()).singleElement().satisfies(p -> assertThat(p.classId()).isEqualTo(16));
        assertThat(both.get(a).toString()).isEqualTo(store.load(a).orElseThrow().toString());
    }

    @Test
    void missingEventIsEmpty() {
        assertThat(store.load("no-such-event")).isEmpty();
    }

    @Test
    void parsersAcceptEnumNamesAndNumbers() {
        assertThat(JdbcRenderInputStore.phase("2")).isEqualTo(Phase.ENDED);
        assertThat(JdbcRenderInputStore.phase("9")).isEqualTo(Phase.STARTED);
        assertThat(JdbcRenderInputStore.phase(null)).isEqualTo(Phase.STARTED);
        assertThat(JdbcRenderInputStore.transitEnd("1")).isEqualTo(RenderInput.TransitEnd.SETTLED);
        assertThat(JdbcRenderInputStore.transitEnd("TRANSIT_END_SETTLED")).isEqualTo(RenderInput.TransitEnd.SETTLED);
        assertThat(JdbcRenderInputStore.transitEnd("7")).isEqualTo(RenderInput.TransitEnd.UNSPECIFIED);
        assertThat(JdbcRenderInputStore.number("NaN")).isNaN();
        assertThat(JdbcRenderInputStore.number("abc")).isNull();
    }

    // ---------------------------------------------------------------- helpers

    private String save(EventDTO.Builder dto) {
        EventDTO built = dto.build();
        assertThat(events.saveIfAbsent(EventMapper.toRecord(built))).isTrue();
        return built.getEventId();
    }

    private EventDTO.Builder base(EventType type, Instant at, int classId, String profileId) {
        return EventDTO.newBuilder()
                .setEventId("test-" + UUID.randomUUID())
                .setCameraId(camera)
                .setType(type)
                .setTrackId(3)
                .setClassId(classId)
                .setProfileId(profileId)
                .setWallTimeUnixMs(at.toEpochMilli());
    }

    private EventDTO.Builder fall(Instant at, int classId, String profileId) {
        return base(EventType.EVENT_TYPE_FALL, at, classId, profileId).setFall(FallData.newBuilder().setAspectAfter(0.5f));
    }

    private EventDTO.Builder loitering(Instant at, LoiteringPhase phase, double dwell, String tag) {
        return base(EventType.EVENT_TYPE_LOITERING, at, 0, "")
                .setSemanticTag(tag)
                .setLoitering(LoiteringData.newBuilder().setPhase(phase).setDwellSec((float) dwell)
                        .setEpisodeId(camera + "-ep1"));
    }

    private static SceneObject companion(int trackId, int classId, String profileId) {
        return SceneObject.newBuilder().setTrackId(trackId).setClassId(classId).setProfileId(profileId).build();
    }

    private String profile(String name, boolean deleted) {
        String id = "p-" + UUID.randomUUID();
        jdbc.sql("""
                        insert into profiles (profile_id, camera_id, name, version, deleted)
                        values (:id, :camera, :name, 1, :deleted)
                        """)
                .param("id", id).param("camera", camera)
                .param("name", deleted ? null : name, Types.VARCHAR)   // tombstone 은 이름이 이미 null
                .param("deleted", deleted)
                .update();
        return id;
    }

    /** 수신 경로가 남기는 후보 감지 행. profileId = 이 감지가 연결된 사람(null = 미할당). */
    private void detection(String localId, Instant at, String profileId) {
        jdbc.sql("""
                        insert into unknowns (event_id, camera_id, local_id, detected_at, profile_id)
                        values (:id, :camera, :local, :at, :profile)
                        """)
                .param("id", "test-" + UUID.randomUUID()).param("camera", camera).param("local", localId)
                .param("at", OffsetDateTime.ofInstant(at, ZoneOffset.UTC))
                .param("profile", profileId, Types.VARCHAR)
                .update();
    }
}
