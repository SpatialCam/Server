package com.spatialcam.server.event;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.client.RestClient;

import com.spatialcam.edge.event.v1.EventType;
import com.spatialcam.server.TestcontainersConfiguration;
import com.spatialcam.server.search.SearchStore;
import com.spatialcam.server.unknown.UnknownDetection;
import com.spatialcam.server.unknown.UnknownStore;

/**
 * 체류 카드 합치기(12-07, {@link EventFolds#stayPair}): 같은 카메라·같은 비어 있지 않은 episode_id 의 Loitering ENDED 가 있으면
 * STARTED 가 피드·사람별 목록·안 읽음 수에서 빠지고 ENDED 가 stayStart 와 (STARTED 의) arrivedVia 를 싣는다. 단건 조회는 STARTED 도
 * 열리고 foldedInto 를 싣는다. 짝은 episode_id 뿐 — track·사람·프로세스가 달라도 접히고, episode_id 가 없으면 접히지 않는다.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.grpc.server.port=0",
        "spatialcam.auth.admin-password=stay-fold-test-admin",
        "spatialcam.auth.jwt-secret=dGVzdC1qd3Qtc2VjcmV0LTAxMjM0NTY3ODlhYmNkZWY="
})
@Import(TestcontainersConfiguration.class)
class StayFoldTests {

    static final String PASSWORD = "quiet-stay-river";
    static final int LOITERING = EventType.EVENT_TYPE_LOITERING.getNumber();
    static final int TRANSIT = EventType.EVENT_TYPE_TRANSIT.getNumber();
    static final int FALL = EventType.EVENT_TYPE_FALL.getNumber();
    static final String SETTLED = "{\"end\":\"TRANSIT_END_SETTLED\"}";

    @Value("${local.server.port}")
    int port;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    EventStore events;

    @Autowired
    EventFeedStore feedStore;

    @Autowired
    SearchStore search;

    @Autowired
    UnknownStore unknowns;

    private RestClient http;
    private String aliceName;
    private String alice;
    private String camera;
    private String process;
    private Instant base;

    @BeforeEach
    void setUp() {
        http = RestClient.builder().baseUrl("http://localhost:" + port)
                .defaultStatusHandler(HttpStatusCode::isError, (req, res) -> { }).build();
        aliceName = newUser();
        alice = login(aliceName);
        camera = newCamera(aliceName);
        base = Instant.now().minusSeconds(3600).truncatedTo(ChronoUnit.MILLIS);
        process = camera + "-" + base.toEpochMilli();
    }

    // ---------------------------------------------------------------- 접히는 경우

    @Test
    void anOngoingStayIsOneStartedCard() {
        String started = stay(process + "-0", "LOITERING_PHASE_STARTED", "ep-1", 4, base);

        List<Map<String, Object>> feed = feed(alice, "");
        assertThat(ids(feed)).containsExactly(started);
        assertThat(feed.get(0)).containsEntry("phase", "STARTED").containsEntry("stayStart", null)
                .containsEntry("foldedInto", null);
        assertThat(one(started)).containsEntry("stayStart", null).containsEntry("foldedInto", null);
        assertThat(unreadCount(alice)).isEqualTo(1);
        assertThat(feedStore.foldsOf(camera, started)).isEqualTo(EventFeedStore.Folds.NONE);
    }

    @Test
    void aFinishedStayIsOneEndedCardThatNamesItsStart() {
        String fall = save(camera, process + "-0", FALL, 1, base.minusSeconds(30), null, null, null);
        String started = stay(process + "-1", "LOITERING_PHASE_STARTED", "ep-1", 4, base);
        String ended = stay(process + "-2", "LOITERING_PHASE_ENDED", "ep-1", 4, base.plusSeconds(90));

        List<Map<String, Object>> feed = feed(alice, "");
        assertThat(ids(feed)).containsExactly(ended, fall);
        assertThat(feed.get(0)).containsEntry("phase", "ENDED").containsEntry("foldedInto", null)
                .containsEntry("arrivedVia", null);
        assertThat(feed.get(0).get("stayStart")).isEqualTo(Map.of("eventId", started, "occurredAt", base.toString()));
        assertThat(feed.get(1)).containsEntry("stayStart", null);
        assertThat(unreadCount(alice)).isEqualTo(2);   // 카드 수와 같다 — 접힌 STARTED 는 세지 않는다

        // 단건 조회: 접힌 STARTED 도 200(stayStart 링크·HLS 경로) — 무엇으로 접혔는지 싣는다. ENDED 는 같은 stayStart
        assertThat(one(started)).containsEntry("phase", "STARTED").containsEntry("foldedInto", ended)
                .containsEntry("stayStart", null);
        assertThat(one(ended).get("stayStart")).isEqualTo(Map.of("eventId", started, "occurredAt", base.toString()));
        assertThat(one(ended)).containsEntry("foldedInto", null);

        // SSE event.created 에 실을 관계
        assertThat(feedStore.foldsOf(camera, ended)).isEqualTo(new EventFeedStore.Folds(List.of(started), null));
        assertThat(feedStore.foldsOf(camera, started)).isEqualTo(new EventFeedStore.Folds(List.of(), ended));
        assertThat(feedStore.foldsOf(camera, fall)).isEqualTo(EventFeedStore.Folds.NONE);
    }

    /** SETTLED → STARTED 접기는 그대로이고, ENDED 가 STARTED 의 arrivedVia 를 물려받는다 — 도착·시작·떠남이 카드 한 장. */
    @Test
    void theEndedCardInheritsTheArrivalOfItsStart() {
        String settled = save(camera, process + "-0", TRANSIT, 4, base, base.plusMillis(4000), SETTLED, null);
        String started = save(camera, process + "-1", LOITERING, 4, base.plusMillis(700), base.plusMillis(6000),
                payload("LOITERING_PHASE_STARTED", "ep-1"), null);

        // 머무는 중: STARTED 카드가 도착을 싣는다(이전과 같다)
        List<Map<String, Object>> ongoing = feed(alice, "");
        assertThat(ids(ongoing)).containsExactly(started);
        assertThat(ongoing.get(0).get("arrivedVia")).isEqualTo(Map.of("eventId", settled, "occurredAt", base.toString()));

        String ended = stay(process + "-2", "LOITERING_PHASE_ENDED", "ep-1", 4, base.plusSeconds(120));
        List<Map<String, Object>> feed = feed(alice, "");
        assertThat(ids(feed)).containsExactly(ended);
        assertThat(feed.get(0).get("arrivedVia")).isEqualTo(Map.of("eventId", settled, "occurredAt", base.toString()));
        assertThat(feed.get(0).get("stayStart"))
                .isEqualTo(Map.of("eventId", started, "occurredAt", base.plusMillis(700).toString()));
        assertThat(unreadCount(alice)).isEqualTo(1);

        assertThat(one(settled)).containsEntry("foldedInto", started);
        assertThat(one(started)).containsEntry("foldedInto", ended);
        assertThat(one(started).get("arrivedVia")).isEqualTo(Map.of("eventId", settled, "occurredAt", base.toString()));
        // STARTED 는 SETTLED 를 접고(folds) 자신은 ENDED 로 접혀 있다
        assertThat(feedStore.foldsOf(camera, started)).isEqualTo(new EventFeedStore.Folds(List.of(settled), ended));
        assertThat(feedStore.foldsOf(camera, ended)).isEqualTo(new EventFeedStore.Folds(List.of(started), null));
    }

    /**
     * 검토 N1: 한 episode 에 STARTED 가 여럿이면(handover 등) 시작 카드(stayStart = 가장 이른 STARTED)와 물려받는 도착(arrivedVia)이
     * 같은 STARTED 에서 온다 — 판정이 더 늦은 다른 STARTED 의 도착이 끼어들지 않는다.
     */
    @Test
    void theInheritedArrivalComesFromTheNamedStart() {
        String settled1 = save(camera, process + "-0", TRANSIT, 4, base, base.plusMillis(4000), SETTLED, null);
        String started1 = save(camera, process + "-1", LOITERING, 4, base.plusMillis(700), base.plusMillis(6000),
                payload("LOITERING_PHASE_STARTED", "ep-1"), null);
        String settled2 = save(camera, process + "-2", TRANSIT, 9, base.plusSeconds(30), base.plusSeconds(34), SETTLED, null);
        String started2 = save(camera, process + "-3", LOITERING, 9, base.plusSeconds(31), base.plusSeconds(36),
                payload("LOITERING_PHASE_STARTED", "ep-1"), null);
        String ended = stay(process + "-4", "LOITERING_PHASE_ENDED", "ep-1", 9, base.plusSeconds(120));

        List<Map<String, Object>> feed = feed(alice, "");
        assertThat(ids(feed)).containsExactly(ended);
        assertThat(feed.get(0).get("stayStart"))
                .isEqualTo(Map.of("eventId", started1, "occurredAt", base.plusMillis(700).toString()));
        assertThat(feed.get(0).get("arrivedVia")).isEqualTo(Map.of("eventId", settled1, "occurredAt", base.toString()));
        assertThat(one(ended).get("arrivedVia")).isEqualTo(Map.of("eventId", settled1, "occurredAt", base.toString()));
        // 두 번째 STARTED 는 자기 도착을 그대로 싣는다(단건 조회)
        assertThat(one(started2).get("arrivedVia"))
                .isEqualTo(Map.of("eventId", settled2, "occurredAt", base.plusSeconds(30).toString()));
    }

    /**
     * d017a9a 검토 n1: 가장 이른 STARTED 에 도착이 없고 뒤의 STARTED 에만 있으면 ENDED 가 그 도착을 싣는다 — 그 SETTLED 는 뒤의
     * STARTED 로 접혀 숨고 그 STARTED 도 ENDED 로 접혀 있어, 여기서 빠지면 피드 어디에도 없다.
     */
    @Test
    void theInheritedArrivalFallsBackToALaterStart() {
        String started1 = save(camera, process + "-0", LOITERING, 4, base, base.plusMillis(3000),
                payload("LOITERING_PHASE_STARTED", "ep-1"), null);
        String settled2 = save(camera, process + "-1", TRANSIT, 9, base.plusSeconds(30), base.plusSeconds(34), SETTLED, null);
        String started2 = save(camera, process + "-2", LOITERING, 9, base.plusSeconds(31), base.plusSeconds(36),
                payload("LOITERING_PHASE_STARTED", "ep-1"), null);
        String ended = stay(process + "-3", "LOITERING_PHASE_ENDED", "ep-1", 9, base.plusSeconds(120));

        List<Map<String, Object>> feed = feed(alice, "");
        assertThat(ids(feed)).containsExactly(ended);
        assertThat(feed.get(0).get("stayStart")).isEqualTo(Map.of("eventId", started1, "occurredAt", base.toString()));
        assertThat(feed.get(0).get("arrivedVia"))
                .isEqualTo(Map.of("eventId", settled2, "occurredAt", base.plusSeconds(30).toString()));
        assertThat(one(started2).get("arrivedVia"))
                .isEqualTo(Map.of("eventId", settled2, "occurredAt", base.plusSeconds(30).toString()));
    }

    /** 가림 뒤 handover: track·사람·엣지 프로세스가 달라도 엣지가 같은 episode 로 묶었으면 한 체류다. */
    @Test
    void handoverWithAnotherTrackIdentityAndProcessStillFolds() {
        String started = save(camera, process + "-0", LOITERING, 4, base, null,
                payload("LOITERING_PHASE_STARTED", "ep-1"), "unknown-1");
        String ended = save(camera, camera + "-" + (base.toEpochMilli() + 5000) + "-0", LOITERING, 9,
                base.plusSeconds(60), null, payload("LOITERING_PHASE_ENDED", "ep-1"), "unknown-2");

        List<Map<String, Object>> feed = feed(alice, "");
        assertThat(ids(feed)).containsExactly(ended);
        assertThat(feed.get(0).get("stayStart")).isEqualTo(Map.of("eventId", started, "occurredAt", base.toString()));
    }

    /** phase 의 숫자 저장(2 = ENDED)·UNSPECIFIED·키 없음(= STARTED)도 같은 해석. STARTED 가 여럿이면 전부 접히고 가장 이른 것이 stayStart. */
    @Test
    void numericAndUnspecifiedPhasesFoldAndTheEarliestStartIsNamed() {
        String first = save(camera, process + "-0", LOITERING, 4, base, null, "{\"episode_id\":\"ep-1\"}", null);
        String second = save(camera, process + "-1", LOITERING, 4, base.plusSeconds(1), null,
                "{\"phase\":\"LOITERING_PHASE_UNSPECIFIED\",\"episode_id\":\"ep-1\"}", null);
        String third = save(camera, process + "-2", LOITERING, 4, base.plusSeconds(2), null,
                "{\"phase\":1,\"episode_id\":\"ep-1\"}", null);
        String ended = save(camera, process + "-3", LOITERING, 4, base.plusSeconds(50), null,
                "{\"phase\":2,\"episode_id\":\"ep-1\"}", null);

        List<Map<String, Object>> feed = feed(alice, "");
        assertThat(ids(feed)).containsExactly(ended);
        assertThat(feed.get(0)).containsEntry("phase", "ENDED");
        assertThat(feed.get(0).get("stayStart")).isEqualTo(Map.of("eventId", first, "occurredAt", base.toString()));
        assertThat(unreadCount(alice)).isEqualTo(1);
        assertThat(feedStore.foldsOf(camera, ended).folds()).containsExactly(first, second, third);
    }

    /** 재연결 뒤 일괄 전송: STARTED 가 ENDED 보다 늦게 저장돼도 도착 즉시 접힌 상태다. */
    @Test
    void aStartedStoredAfterItsEndedIsFoldedOnArrival() {
        String ended = stay(process + "-1", "LOITERING_PHASE_ENDED", "ep-1", 4, base.plusSeconds(40));
        assertThat(one(ended)).containsEntry("stayStart", null);
        assertThat(postSeen(alice, List.of(ended))).isEqualTo(204);
        assertThat(unreadCount(alice)).isZero();

        String started = stay(process + "-0", "LOITERING_PHASE_STARTED", "ep-1", 4, base);

        List<Map<String, Object>> feed = feed(alice, "");
        assertThat(ids(feed)).containsExactly(ended);
        assertThat(feed.get(0).get("stayStart")).isEqualTo(Map.of("eventId", started, "occurredAt", base.toString()));
        assertThat(feedStore.foldsOf(camera, started)).isEqualTo(new EventFeedStore.Folds(List.of(), ended));
        // 읽음 지점(ENDED 수신 시각)보다 늦게 수신됐지만 접힌 행이라 안 읽음으로 되살아나지 않는다
        assertThat(unreadCount(alice)).isZero();
    }

    // ---------------------------------------------------------------- 접히지 않는 경우

    @Test
    void anEndedWithoutAStartedStaysAsItIs() {
        String ended = stay(process + "-0", "LOITERING_PHASE_ENDED", "ep-1", 4, base);

        List<Map<String, Object>> feed = feed(alice, "");
        assertThat(ids(feed)).containsExactly(ended);
        assertThat(feed.get(0)).containsEntry("stayStart", null).containsEntry("foldedInto", null);
        assertThat(unreadCount(alice)).isEqualTo(1);
        assertThat(feedStore.foldsOf(camera, ended)).isEqualTo(EventFeedStore.Folds.NONE);
    }

    /** episode_id 가 빈 문자열이거나 없는 옛 엣지 이벤트는 서로 짝짓지 않는다 — 빈 값끼리 한 체류로 묶이면 남의 체류가 숨는다. */
    @Test
    void emptyOrMissingEpisodeIdsNeverPair() {
        String startedEmpty = stay(process + "-0", "LOITERING_PHASE_STARTED", "", 4, base);
        String endedEmpty = stay(process + "-1", "LOITERING_PHASE_ENDED", "", 4, base.plusSeconds(10));
        String startedNone = save(camera, process + "-2", LOITERING, 5, base.plusSeconds(20), null,
                "{\"phase\":\"LOITERING_PHASE_STARTED\"}", null);
        String endedNone = save(camera, process + "-3", LOITERING, 5, base.plusSeconds(30), null,
                "{\"phase\":\"LOITERING_PHASE_ENDED\"}", null);
        String startedNull = save(camera, process + "-4", LOITERING, 6, base.plusSeconds(40), null, null, null);
        // 한쪽만 episode 가 있는 쌍도 접히지 않는다
        String startedNamed = stay(process + "-5", "LOITERING_PHASE_STARTED", "ep-1", 7, base.plusSeconds(50));
        String endedOther = stay(process + "-6", "LOITERING_PHASE_ENDED", "ep-2", 7, base.plusSeconds(60));

        List<Map<String, Object>> feed = feed(alice, "");
        assertThat(ids(feed)).containsExactly(endedOther, startedNamed, startedNull, endedNone, startedNone, endedEmpty,
                startedEmpty);
        assertThat(feed).allSatisfy(e -> assertThat(e).containsEntry("stayStart", null).containsEntry("foldedInto", null));
        assertThat(unreadCount(alice)).isEqualTo(7);
        assertThat(one(startedEmpty)).containsEntry("foldedInto", null);
        assertThat(feedStore.foldsOf(camera, endedEmpty)).isEqualTo(EventFeedStore.Folds.NONE);
        assertThat(feedStore.foldsOf(camera, endedNone)).isEqualTo(EventFeedStore.Folds.NONE);
    }

    /**
     * 격리: episode_id 는 엣지가 정하는 문자열이라 다른 카메라·다른 계정과 겹칠 수 있다. 같은 카메라일 때만 짝이다 — 남의 ENDED 가 내
     * STARTED 를 숨기지도, 내 STARTED 의 id·시각이 남의 ENDED 에 실리지도 않는다.
     */
    @Test
    void theSameEpisodeIdOnAnotherCameraOrAccountNeverFolds() {
        String secondCamera = newCamera(aliceName);
        String bobName = newUser();
        String bob = login(bobName);
        String bobCamera = newCamera(bobName);

        String started = stay(process + "-0", "LOITERING_PHASE_STARTED", "ep-shared", 4, base);
        String endedOnMyOther = save(secondCamera, secondCamera + "-" + base.toEpochMilli() + "-0", LOITERING, 4,
                base.plusSeconds(30), null, payload("LOITERING_PHASE_ENDED", "ep-shared"), null);
        String endedOfBob = save(bobCamera, bobCamera + "-" + base.toEpochMilli() + "-0", LOITERING, 4,
                base.plusSeconds(60), null, payload("LOITERING_PHASE_ENDED", "ep-shared"), null);

        List<Map<String, Object>> mine = feed(alice, "");
        assertThat(ids(mine)).containsExactly(endedOnMyOther, started);
        assertThat(mine).allSatisfy(e -> assertThat(e).containsEntry("stayStart", null).containsEntry("foldedInto", null));
        assertThat(one(started)).containsEntry("foldedInto", null);
        assertThat(unreadCount(alice)).isEqualTo(2);

        List<Map<String, Object>> bobs = feed(bob, "");
        assertThat(ids(bobs)).containsExactly(endedOfBob);
        assertThat(bobs.get(0)).containsEntry("stayStart", null);
        assertThat(unreadCount(bob)).isEqualTo(1);

        assertThat(feedStore.foldsOf(bobCamera, endedOfBob)).isEqualTo(EventFeedStore.Folds.NONE);
        assertThat(feedStore.foldsOf(camera, started)).isEqualTo(EventFeedStore.Folds.NONE);
        // 카메라를 잘못 짚은 조회도 남의 이벤트를 돌려주지 않는다
        assertThat(feedStore.foldsOf(camera, endedOfBob)).isEqualTo(EventFeedStore.Folds.NONE);
    }

    // ---------------------------------------------------------------- 사람별 목록

    /**
     * 사람별 목록은 접는 ENDED 도 그 사람 목록에 있을 때만 STARTED 를 뺀다(SETTLED 접기의 S-1 과 같은 규칙) — 재식별 차이로 ENDED 가
     * 다른 사람이면 그 사람 목록에 STARTED 가 남는다(체류가 통째로 사라지지 않게). 전체 피드에서는 셋 다 ENDED 한 장이다.
     */
    @Test
    void personListFoldsOnlyWhenTheEndedIsTheirsToo() {
        String detection = "test-" + UUID.randomUUID();
        float[] embedding = new float[512];
        embedding[0] = 1f;
        unknowns.insertIfAbsent(new UnknownDetection(detection, camera, "unknown-70", base.minusSeconds(100), embedding,
                -1f, null));
        ResponseEntity<Map> registered = http.post().uri("/api/profiles")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + alice).contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("name", "엄마", "unknownEventIds", List.of(detection))).retrieve().toEntity(Map.class);
        assertThat(registered.getStatusCode().value()).as("register %s", registered.getBody()).isEqualTo(201);
        String mom = (String) registered.getBody().get("profileId");

        String startedBoth = person(process + "-0", "LOITERING_PHASE_STARTED", "ep-a", 0, "unknown-70");
        String endedBoth = person(process + "-1", "LOITERING_PHASE_ENDED", "ep-a", 10, "unknown-70");
        String startedHers = person(process + "-2", "LOITERING_PHASE_STARTED", "ep-b", 20, "unknown-70");
        String endedOther = person(process + "-3", "LOITERING_PHASE_ENDED", "ep-b", 30, "unknown-71");
        String startedOther = person(process + "-4", "LOITERING_PHASE_STARTED", "ep-c", 40, "unknown-71");
        String endedHers = person(process + "-5", "LOITERING_PHASE_ENDED", "ep-c", 50, "unknown-70");

        List<Map<String, Object>> momList = feed(alice, "?profileId=" + mom);
        assertThat(ids(momList)).containsExactly(endedHers, startedHers, endedBoth);
        assertThat(momList).allSatisfy(e -> assertThat(e).containsEntry("foldedInto", null));   // 목록에 보이면 그 목록 기준 접히지 않음
        assertThat(momList.get(0).get("stayStart"))
                .isEqualTo(Map.of("eventId", startedOther, "occurredAt", base.plusSeconds(40).toString()));
        assertThat(momList.get(1)).containsEntry("phase", "STARTED").containsEntry("stayStart", null);
        assertThat(momList.get(2).get("stayStart"))
                .isEqualTo(Map.of("eventId", startedBoth, "occurredAt", base.toString()));

        // 사람별 목록의 페이지도 접힌 행이 자리를 차지하지 않는다
        List<Object> paged = walk(alice, "profileId=" + mom + "&", 1);
        assertThat(paged).containsExactly(endedHers, startedHers, endedBoth);

        assertThat(ids(feed(alice, ""))).containsExactly(endedHers, endedOther, endedBoth);
    }

    /**
     * 검토 N2 — 지금 동작을 고정한다(알려진 한계, JdbcEventFeedStore.notFoldedForPerson): 사람별 목록에서 도착(SETTLED)·떠남(ENDED)은
     * 그 사람이고 시작(STARTED)만 재식별 차이로 다른 사람이면 SETTLED 카드가 남고 ENDED 도 그 SETTLED 를 arrivedVia 로 싣는다(화면의
     * hideFolded 가 SETTLED 를 숨긴다). 페이지는 그래도 겹침·누락 없이 끝난다. 체류가 안 끝났으면 SETTLED 만 남는다(S-1 그대로).
     */
    @Test
    void personListMixedArrivalKeepsTheSettledCardForNow() {
        String mom = registerMom();
        String settled = save(camera, process + "-0", TRANSIT, 4, base, base.plusMillis(4000), SETTLED, "unknown-70");
        String started = save(camera, process + "-1", LOITERING, 4, base.plusMillis(700), base.plusMillis(6000),
                payload("LOITERING_PHASE_STARTED", "ep-1"), "unknown-71");
        String ended = save(camera, process + "-2", LOITERING, 4, base.plusSeconds(120), null,
                payload("LOITERING_PHASE_ENDED", "ep-1"), "unknown-70");
        // 아직 안 끝난 체류: SETTLED 는 그 사람, STARTED 는 다른 사람
        String settledOpen = save(camera, process + "-3", TRANSIT, 5, base.plusSeconds(300), base.plusSeconds(304), SETTLED,
                "unknown-70");
        save(camera, process + "-4", LOITERING, 5, base.plusMillis(300_700), base.plusSeconds(306),
                payload("LOITERING_PHASE_STARTED", "ep-2"), "unknown-71");

        List<Map<String, Object>> momList = feed(alice, "?profileId=" + mom);
        assertThat(ids(momList)).containsExactly(settledOpen, ended, settled);
        assertThat(momList.get(1).get("arrivedVia")).isEqualTo(Map.of("eventId", settled, "occurredAt", base.toString()));
        assertThat(momList.get(1).get("stayStart"))
                .isEqualTo(Map.of("eventId", started, "occurredAt", base.plusMillis(700).toString()));
        assertThat(walk(alice, "profileId=" + mom + "&", 1)).containsExactly(settledOpen, ended, settled);
        // 전체 피드는 한 장(ENDED)
        assertThat(ids(feed(alice, ""))).doesNotContain(settled, started).contains(ended);
    }

    // ---------------------------------------------------------------- 페이지·읽음·삭제·설명·검색

    /**
     * keyset pagination: 접기가 limit 앞(SQL)이라 마지막 전 페이지는 모두 꽉 차고, 겹침·누락·빈 페이지 반복이 없다. 접힌 STARTED 가
     * 보이는 카드와 같은 밀리초(커서 경계)에 있어도 같다.
     */
    @Test
    void pagesStayFullAndNeverRepeatOrSkipAcrossFoldedRows() {
        List<String> visible = new ArrayList<>();
        int seq = 0;
        for (int i = 0; i < 6; i++) {
            Instant at = base.plusSeconds(i * 100L);
            // 체류 i: STARTED(접힘) · 같은 밀리초의 FALL(보임) · ENDED(보임)
            stay(process + "-" + seq++, "LOITERING_PHASE_STARTED", "ep-" + i, 10 + i, at);
            String fall = save(camera, process + "-" + seq++, FALL, 1, at, null, null, null);
            String ended = stay(process + "-" + seq++, "LOITERING_PHASE_ENDED", "ep-" + i, 10 + i, at.plusSeconds(50));
            visible.add(0, fall);
            visible.add(0, ended);
        }
        // 맨 위에 진행 중인 체류 하나(접히지 않음)
        visible.add(0, stay(process + "-" + seq, "LOITERING_PHASE_STARTED", "ep-open", 30, base.plusSeconds(1000)));
        assertThat(visible).hasSize(13);

        for (int limit : new int[] {1, 2, 3, 5}) {
            assertThat(walk(alice, "", limit)).as("limit %d", limit).containsExactlyElementsOf(visible);
        }
        assertThat(ids(feed(alice, "?limit=200"))).containsExactlyElementsOf(visible);
        assertThat(unreadCount(alice)).isEqualTo(13);
    }

    /** 읽음: 보이는 ENDED 카드만 seen 으로 보내면 된다. STARTED 가 ENDED 보다 늦게 수신돼 있어도 안 읽음으로 남지 않는다. */
    @Test
    void seeingTheEndedCardClearsTheStay() {
        String started = stay(process + "-0", "LOITERING_PHASE_STARTED", "ep-1", 4, base);
        String ended = stay(process + "-1", "LOITERING_PHASE_ENDED", "ep-1", 4, base.plusSeconds(40));
        jdbc.sql("update events set received_at = received_at + interval '5 seconds' where event_id = ?")
                .param(started).update();
        assertThat(unreadCount(alice)).isEqualTo(1);

        assertThat(postSeen(alice, List.of(ended))).isEqualTo(204);

        assertThat(unreadCount(alice)).isZero();
        assertThat(feed(alice, "").get(0)).containsEntry("eventId", ended).containsEntry("unread", false);
        // 옛 화면이 접힌 STARTED id 를 보내도 그대로 처리된다
        assertThat(postSeen(alice, List.of(started))).isEqualTo(204);
        assertThat(unreadCount(alice)).isZero();
    }

    /** 삭제는 그대로: ENDED 카드를 지우면 접혀 있던 STARTED 와 그 STARTED 로 접혀 있던 도착까지 사라진다. */
    @Test
    void deletingTheEndedCardRemovesTheFoldedStartAndArrival() {
        String settled = save(camera, process + "-0", TRANSIT, 4, base, base.plusMillis(4000), SETTLED, null);
        String started = save(camera, process + "-1", LOITERING, 4, base.plusMillis(700), base.plusMillis(6000),
                payload("LOITERING_PHASE_STARTED", "ep-1"), null);
        String ended = stay(process + "-2", "LOITERING_PHASE_ENDED", "ep-1", 4, base.plusSeconds(120));
        String other = stay(process + "-3", "LOITERING_PHASE_STARTED", "ep-2", 8, base.plusSeconds(10));
        assertThat(ids(feed(alice, ""))).containsExactly(ended, other);

        assertThat(http.delete().uri("/api/events/{id}", ended).header(HttpHeaders.AUTHORIZATION, "Bearer " + alice)
                .retrieve().toBodilessEntity().getStatusCode().value()).isEqualTo(204);

        assertThat(ids(feed(alice, ""))).containsExactly(other);
        for (String gone : List.of(settled, started, ended)) {
            assertThat(status(gone)).as(gone).isEqualTo(404);
        }
        assertThat(unreadCount(alice)).isEqualTo(1);
    }

    /**
     * 설명 수정본(사용자 결정 2): 머무는 중 STARTED 카드에 쓴 설명은 떠난 뒤 ENDED 카드에 그대로 보인다(ENDED 에 자기 수정본이 없을
     * 때, 표시만). ENDED 카드를 고치면 ENDED 의 수정본이 이기고 STARTED 의 것은 그대로 남는다.
     */
    @Test
    void aDescriptionWrittenWhileStayingShowsOnTheEndedCard() {
        String started = stay(process + "-0", "LOITERING_PHASE_STARTED", "ep-1", 4, base);
        assertThat(patchTag(started, "소파에서 책을 읽었다").get("description")).isEqualTo("소파에서 책을 읽었다");

        String ended = stay(process + "-1", "LOITERING_PHASE_ENDED", "ep-1", 4, base.plusSeconds(300));
        assertThat(feed(alice, "").get(0)).containsEntry("eventId", ended).containsEntry("description", "소파에서 책을 읽었다");
        assertThat(one(ended)).containsEntry("description", "소파에서 책을 읽었다");
        // 수정본 행은 복사되지 않는다 — ENDED 의 색인 문장·EventTagService 는 그대로
        assertThat(jdbc.sql("select event_id from event_tag_overrides where event_id in (?, ?)").params(started, ended)
                .query(String.class).list()).containsExactly(started);

        assertThat(patchTag(ended, "책을 다 읽고 일어났다").get("description")).isEqualTo("책을 다 읽고 일어났다");
        assertThat(feed(alice, "").get(0)).containsEntry("description", "책을 다 읽고 일어났다");
        assertThat(one(started)).containsEntry("description", "소파에서 책을 읽었다");

        // 다른 체류에는 번지지 않는다
        stay(process + "-2", "LOITERING_PHASE_STARTED", "ep-2", 5, base.plusSeconds(400));
        String otherEnded = stay(process + "-3", "LOITERING_PHASE_ENDED", "ep-2", 5, base.plusSeconds(500));
        assertThat((String) one(otherEnded).get("description")).isNotBlank().doesNotContain("책");
    }

    /** 검색은 바꾸지 않았다: 필터 질의는 체류당 1건(최신 = ENDED)이고, 그 대표를 피드 모양으로 읽으면 stayStart 가 실린다. */
    @Test
    void searchStillShowsOneRepresentativePerStay() {
        String started = stay(process + "-0", "LOITERING_PHASE_STARTED", "ep-1", 4, base);
        String ended = stay(process + "-1", "LOITERING_PHASE_ENDED", "ep-1", 4, base.plusSeconds(40));
        String ongoing = stay(process + "-2", "LOITERING_PHASE_STARTED", "ep-2", 5, base.plusSeconds(60));

        assertThat(search.newest(Set.of(camera), null, null, null, 10))
                .containsExactly(new SearchStore.Folded(ongoing, "ep-2"), new SearchStore.Folded(ended, "ep-1"));
        assertThat(one(ended).get("stayStart")).isEqualTo(Map.of("eventId", started, "occurredAt", base.toString()));
    }

    // ---------------------------------------------------------------- helpers

    private static String payload(String phase, String episode) {
        return "{\"phase\":\"" + phase + "\",\"episode_id\":\"" + episode + "\"}";
    }

    /** 카메라의 로컬 id unknown-70 을 "엄마" 프로필로 등록한다 — 그 프로필 id. */
    @SuppressWarnings("unchecked")
    private String registerMom() {
        String detection = "test-" + UUID.randomUUID();
        float[] embedding = new float[512];
        embedding[0] = 1f;
        unknowns.insertIfAbsent(new UnknownDetection(detection, camera, "unknown-70", base.minusSeconds(100), embedding,
                -1f, null));
        ResponseEntity<Map> registered = http.post().uri("/api/profiles")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + alice).contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("name", "엄마", "unknownEventIds", List.of(detection))).retrieve().toEntity(Map.class);
        assertThat(registered.getStatusCode().value()).as("register %s", registered.getBody()).isEqualTo(201);
        return (String) registered.getBody().get("profileId");
    }

    private String stay(String id, String phase, String episode, int track, Instant at) {
        return save(camera, id, LOITERING, track, at, null, payload(phase, episode), null);
    }

    private String person(String id, String phase, String episode, int afterSec, String localId) {
        return save(camera, id, LOITERING, 4, base.plusSeconds(afterSec), null, payload(phase, episode), localId);
    }

    private String save(String cameraId, String id, int type, int track, Instant at, Instant judged, String payload,
                        String localId) {
        assertThat(events.saveIfAbsent(new EventRecord(id, cameraId, type, track, 0, null, null, null, null, localId,
                false, payload, at, new byte[] {1}, List.of(), List.of(), judged == null ? null : judged.toEpochMilli())))
                .isTrue();
        return id;
    }

    /** 더 보기를 끝까지 — 마지막 전 페이지는 꽉 차 있어야 하고, 빈 페이지가 나오면 끝난다. 반복(무한 루프)은 상한으로 막는다. */
    private List<Object> walk(String token, String filter, int limit) {
        List<Object> seen = new ArrayList<>();
        String query = "?" + filter + "limit=" + limit;
        for (int page = 0; page < 60; page++) {
            List<Map<String, Object>> items = feed(token, query);
            if (items.isEmpty()) {
                return seen;
            }
            if (page > 0) {
                assertThat(seen.size() % limit).as("a page before the last was short (limit %d)", limit).isZero();
            }
            seen.addAll(ids(items));
            Map<String, Object> last = items.get(items.size() - 1);
            query = "?" + filter + "limit=" + limit + "&before=" + last.get("occurredAt") + "&beforeId=" + last.get("eventId");
        }
        throw new AssertionError("pagination did not end: " + seen);
    }

    private String newUser() {
        String name = "u" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        assertThat(http.post().uri("/api/auth/signup").contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("username", name, "password", PASSWORD, "privacyConsent", true))
                .retrieve().toBodilessEntity().getStatusCode().value()).isEqualTo(201);
        return name;
    }

    private String login(String name) {
        return (String) http.post().uri("/api/auth/login").contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("username", name, "password", PASSWORD)).retrieve().toEntity(Map.class).getBody()
                .get("access_token");
    }

    private String newCamera(String owner) {
        String id = "cam-stay-" + UUID.randomUUID();
        jdbc.sql("""
                        insert into cameras (camera_id, secret_hash, owner_id, claimed_at)
                        values (:camera, '{noop}unused', (select id from users where username = :user), now())
                        """).param("camera", id).param("user", owner).update();
        return id;
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> feed(String token, String query) {
        ResponseEntity<List> res = http.get().uri("/api/events" + query)
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + token).retrieve().toEntity(List.class);
        assertThat(res.getStatusCode().value()).as("feed %s", res.getBody()).isEqualTo(200);
        return res.getBody();
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> one(String eventId) {
        ResponseEntity<Map> res = http.get().uri("/api/events/{id}", eventId)
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + alice).retrieve().toEntity(Map.class);
        assertThat(res.getStatusCode().value()).as("event %s", res.getBody()).isEqualTo(200);
        return res.getBody();
    }

    private int status(String eventId) {
        return http.get().uri("/api/events/{id}", eventId).header(HttpHeaders.AUTHORIZATION, "Bearer " + alice)
                .retrieve().toBodilessEntity().getStatusCode().value();
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> patchTag(String eventId, String text) {
        ResponseEntity<Map> res = http.patch().uri("/api/events/{id}/tag", eventId)
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + alice).contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("text", text)).retrieve().toEntity(Map.class);
        assertThat(res.getStatusCode().value()).as("patch %s", res.getBody()).isEqualTo(200);
        return res.getBody();
    }

    private int postSeen(String token, List<String> eventIds) {
        return http.post().uri("/api/events/seen").header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                .contentType(MediaType.APPLICATION_JSON).body(Map.of("eventIds", eventIds))
                .retrieve().toBodilessEntity().getStatusCode().value();
    }

    private long unreadCount(String token) {
        return ((Number) http.get().uri("/api/events/unread-count").header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                .retrieve().toEntity(Map.class).getBody().get("count")).longValue();
    }

    private static List<Object> ids(List<Map<String, Object>> feed) {
        return feed.stream().map(e -> e.get("eventId")).toList();
    }
}
