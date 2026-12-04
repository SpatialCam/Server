package com.spatialcam.server.event;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.RestClient;

import com.spatialcam.edge.event.v1.EventType;
import com.spatialcam.server.TestcontainersConfiguration;
import com.spatialcam.server.auth.AuthCookies;
import com.spatialcam.server.clip.ClipRecord;
import com.spatialcam.server.clip.ClipStore;
import com.spatialcam.server.profile.ProfileService;
import com.spatialcam.server.unknown.UnknownDetection;
import com.spatialcam.server.unknown.UnknownStore;

/**
 * 이벤트 피드 통합 테스트(+ 4d-2c 읽음 지점): 실제 Tomcat + Postgres. 이벤트·클립·후보는 수신 경로의 저장 포트로 직접 넣는다
 * (gRPC 전송 자체는 EdgeEventGrpcServiceTests·ClipUploadTests 가 검증). 링크는 presigned URL 문자열만 본다 —
 * 서명은 로컬 계산이라 스토리지 컨테이너가 없어도 만들어진다(실제 다운로드는 ProfileApiTests 가 검증한 같은 경로).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.grpc.server.port=0",
        "spatialcam.auth.admin-password=" + EventFeedTests.ADMIN_PASSWORD,
        "spatialcam.auth.jwt-secret=dGVzdC1qd3Qtc2VjcmV0LTAxMjM0NTY3ODlhYmNkZWY="
})
@Import(TestcontainersConfiguration.class)
@org.junit.jupiter.api.extension.ExtendWith(org.springframework.boot.test.system.OutputCaptureExtension.class)
class EventFeedTests {

    static final String ADMIN_PASSWORD = "feed-test-admin";
    static final String PASSWORD = "quiet-feed-river";
    static final int FALL = EventType.EVENT_TYPE_FALL.getNumber();
    static final int LOITERING = EventType.EVENT_TYPE_LOITERING.getNumber();
    static final int TRANSIT = EventType.EVENT_TYPE_TRANSIT.getNumber();

    @Value("${local.server.port}")
    int port;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    EventStore events;

    @Autowired
    ClipStore clips;

    @Autowired
    UnknownStore unknowns;

    private RestClient http;
    @Autowired
    EventFeedStore feedStore;

    @Autowired
    EventFeedService feedService;

    @Autowired
    ProfileService profileService;

    @Autowired
    TransactionTemplate tx;

    private String alice;
    private String bob;
    private String aliceName;
    private String bobName;
    private String cameraA;
    private String cameraB;
    /** 이벤트 시각의 기준 (밀리초로 자름 — 응답의 ISO 시각과 정확히 비교하려고). 카메라가 테스트마다 새것이라 섞이지 않는다. */
    private Instant base;

    @BeforeEach
    void setUp() {
        http = RestClient.builder().baseUrl("http://localhost:" + port)
                .defaultStatusHandler(HttpStatusCode::isError, (req, res) -> { }).build();
        aliceName = newUser();
        bobName = newUser();
        alice = login(aliceName, PASSWORD);
        bob = login(bobName, PASSWORD);
        cameraA = "cam-a-" + UUID.randomUUID();
        cameraB = "cam-b-" + UUID.randomUUID();
        own(aliceName, cameraA);
        own(bobName, cameraB);
        base = Instant.now().truncatedTo(ChronoUnit.MILLIS);
    }

    @Test
    void feedShowsOnlyMyCamerasNewestFirst() {
        String a1 = event(cameraA, FALL, base.minusSeconds(3), "넘어짐", null);
        String b1 = event(cameraB, FALL, base.minusSeconds(2), "넘어짐", null);
        String a2 = event(cameraA, FALL, base.minusSeconds(1), "다시 넘어짐", null);

        assertThat(ids(feed(alice, ""))).containsExactly(a2, a1);
        assertThat(ids(feed(bob, ""))).containsExactly(b1);
    }

    @Test
    void itemCarriesTypeDescriptionAndTime() {
        String id = event(cameraA, FALL, base, "거실에서 사람이 넘어짐", "unknown-1");
        String unknownType = event(cameraA, 99, base.minusSeconds(1), null, null);   // 엣지가 먼저 추가한 종류

        List<Map<String, Object>> feed = feed(alice, "");
        Map<String, Object> fall = feed.get(0);
        assertThat(fall).containsEntry("eventId", id).containsEntry("cameraId", cameraA)
                .containsEntry("type", "FALL").containsEntry("typeCode", FALL).containsEntry("classId", 0)
                .containsEntry("description", "등록되지 않은 사람이 넘어졌다.")   // 서버 렌더러 문장(6-3 E) — 엣지 태그 아님
                .containsEntry("localId", "unknown-1")
                .containsEntry("snapshotUrl", null);
        assertThat(Instant.parse((String) fall.get("occurredAt"))).isEqualTo(base);
        assertThat(feed.get(1)).containsEntry("eventId", unknownType)
                .containsEntry("type", "UNRECOGNIZED").containsEntry("typeCode", 99)
                .containsEntry("description", null);                                       // 서버가 모르는 종류
    }

    @Test
    void localIdResolvesToNameOnceRegistered() {
        // 엣지 로컬 id unknown-3 으로 찍힌 이벤트 — 아직 이름 없음
        String fall = event(cameraA, FALL, base, "넘어짐", "unknown-3");
        assertThat(feed(alice, "").get(0)).containsEntry("eventId", fall).containsEntry("personName", null);

        // 같은 로컬 id 의 후보를 "엄마" 로 등록하면, 등록 전에 찍힌 이벤트도 이름으로 보인다
        String candidate = "test-" + UUID.randomUUID();
        float[] embedding = new float[512];
        embedding[0] = 1f;
        unknowns.insertIfAbsent(new UnknownDetection(candidate, cameraA, "unknown-3", base.minusSeconds(10),
                embedding, -1f, null));
        ResponseEntity<Map> registered = http.post().uri("/api/profiles")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + alice).contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("name", "엄마", "unknownEventIds", List.of(candidate))).retrieve().toEntity(Map.class);
        assertThat(registered.getStatusCode().value()).isEqualTo(201);

        assertThat(feed(alice, "").get(0)).containsEntry("eventId", fall).containsEntry("personName", "엄마");

        // 프로필을 지우면 이름도 사라진다 (tombstone)
        http.delete().uri("/api/profiles/" + registered.getBody().get("profileId"))
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + alice).retrieve().toBodilessEntity();
        assertThat(feed(alice, "").get(0)).containsEntry("personName", null);
    }

    @Test
    void reusedLocalIdFollowsItsLatestDetectionEvenWhenUnassigned() {
        // 엣지가 재시작해 unknown-30 번호를 새 사람에게 다시 쓴 경우: 최신 감지 행이 지금 그 번호의 사람이다
        String fall = event(cameraA, FALL, base, "넘어짐", "unknown-30");
        register(alice, "엄마", detection(cameraA, "unknown-30", base.minusSeconds(100)));
        assertThat(feed(alice, "").get(0)).containsEntry("eventId", fall).containsEntry("personName", "엄마");

        detection(cameraA, "unknown-30", base.minusSeconds(10));   // 새 사람 X — 아직 이름 없음
        assertThat(feed(alice, "").get(0)).containsEntry("eventId", fall).containsEntry("personName", null);
    }

    @Test
    void latestLinkToADeletedPersonDoesNotFallBackToAnOlderOne() {
        String fall = event(cameraA, FALL, base, "넘어짐", "unknown-31");
        register(alice, "민수", detection(cameraA, "unknown-31", base.minusSeconds(100)));
        String jisu = register(alice, "지수", detection(cameraA, "unknown-31", base.minusSeconds(10)));
        assertThat(feed(alice, "").get(0)).containsEntry("eventId", fall).containsEntry("personName", "지수");

        http.delete().uri("/api/profiles/" + jisu)
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + alice).retrieve().toBodilessEntity();
        assertThat(feed(alice, "").get(0)).containsEntry("eventId", fall).containsEntry("personName", null);
    }

    @Test
    void eventsBeforeANumberIsReusedKeepTheEarlierPerson() {
        // as-of: 이벤트는 자기 발생 시각 이전의 최신 감지로 푼다 — 크래시 전 엄마의 이벤트는 재사용 뒤에도 엄마
        register(alice, "엄마", detection(cameraA, "unknown-32", base.minusSeconds(100)));
        String before = event(cameraA, FALL, base.minusSeconds(50), "엄마가 넘어짐", "unknown-32");
        detection(cameraA, "unknown-32", base.minusSeconds(10));   // 재사용: 새 사람 X
        String after = event(cameraA, FALL, base, "X 가 넘어짐", "unknown-32");

        assertThat(itemOf(alice, before)).containsEntry("personName", "엄마").containsEntry("localId", "unknown-32");
        assertThat(itemOf(alice, after)).containsEntry("personName", null).containsEntry("localId", "unknown-32");
    }

    @Test
    void detectionInTheSameFrameAsTheEventResolves() {
        // 엣지는 새 unknown-N 을 판정 프레임에서 만들고 UnknownDetected 를 먼저 보낸다 → 같은 시각이어도 풀려야 한다
        register(alice, "엄마", detection(cameraA, "unknown-33", base));
        String fall = event(cameraA, FALL, base, "넘어짐", "unknown-33");

        assertThat(itemOf(alice, fall)).containsEntry("personName", "엄마");
    }

    @Test
    void nonPersonSubjectIsNeverNamed() {
        // 구 엣지: 주체 클래스가 흔들려 개(16) 이벤트에 사람 id 가 실린 경우 — 저장은 그대로, 읽을 때 무시
        register(alice, "엄마", detection(cameraA, "unknown-34", base.minusSeconds(100)));
        String dog = eventOfClass(cameraA, 16, base, "unknown-34");

        assertThat(itemOf(alice, dog)).containsEntry("personName", null).containsEntry("localId", null)
                .containsEntry("classId", 16);   // 주체 클래스는 그대로 — 화면이 개 아이콘·이름표를 고른다
        assertThat(jdbc.sql("select profile_id from events where event_id = ?").param(dog)
                .query(String.class).single()).isEqualTo("unknown-34");
    }

    // ---------------------------------------------------------------- 함께 있던 대상 (V9 event_participants)

    @Test
    @SuppressWarnings("unchecked")
    void companionsAreListedInEdgeOrderWithTheSameNameRule() {
        register(alice, "엄마", detection(cameraA, "unknown-40", base.minusSeconds(100)));
        String fall = eventWithCompanions(cameraA, base, List.of(
                new EventRecord.Participant(11, 0, null, "unknown-40", false),   // 등록된 엄마
                new EventRecord.Participant(12, 16, null, "unknown-40", false),  // 개 — 사람 id 가 실려 와도 무시
                new EventRecord.Participant(13, 0, null, "unknown-41", false),   // 아직 이름 없는 사람
                new EventRecord.Participant(14, 0, null, null, false)));         // Re-ID 해석 전

        List<Map<String, Object>> companions = (List<Map<String, Object>>) itemOf(alice, fall).get("companions");
        assertThat(companions).hasSize(4);
        assertThat(companions.get(0)).containsEntry("classId", 0).containsEntry("localId", "unknown-40")
                .containsEntry("personName", "엄마").containsKey("profileId");
        assertThat(companions.get(0).get("profileId")).asString().startsWith("p-");
        assertThat(companions.get(1)).containsEntry("classId", 16).containsEntry("localId", null)
                .containsEntry("profileId", null).containsEntry("personName", null);
        assertThat(companions.get(2)).containsEntry("classId", 0).containsEntry("localId", "unknown-41")
                .containsEntry("profileId", null).containsEntry("personName", null);
        assertThat(companions.get(3)).containsEntry("classId", 0).containsEntry("localId", null)
                .containsEntry("personName", null);
    }

    @Test
    void asOfToleratesADetectionStampedJustAfterTheEvent() {
        // 엣지는 이벤트마다 발생 시각을 따로 찍는다 — 같은 프레임의 감지가 1ms 늦게 찍혀도 풀려야 한다
        String fall = event(cameraA, FALL, base, "넘어짐", "unknown-50");
        register(alice, "엄마", detection(cameraA, "unknown-50", base.plusMillis(1)));
        // 여유(5초) 밖의 감지는 이 이벤트 이후의 사람이다
        String other = event(cameraA, FALL, base.minusSeconds(30), "넘어짐", "unknown-51");
        register(alice, "아빠", detection(cameraA, "unknown-51", base.minusSeconds(30).plusSeconds(6)));

        assertThat(itemOf(alice, fall)).containsEntry("personName", "엄마");
        assertThat(itemOf(alice, other)).containsEntry("personName", null);
    }

    @Test
    void asOfCoversTheEdgeLeadOfAStartedEvent() {
        // 엣지 a95b75a: 발생 시각 = 판정 − 앞당김(최대 3.5 s, Loitering STARTED). 감지 시각은 판정 프레임 그대로라
        // 같은 프레임에서 생긴 사람의 감지가 이벤트보다 3.5 s 늦게 찍힌다 — 여유(5 s)가 이보다 커야 한다(불변식)
        String started = event(cameraA, EventType.EVENT_TYPE_LOITERING.getNumber(), base, "머무름 시작", "unknown-52");
        register(alice, "엄마", detection(cameraA, "unknown-52", base.plusMillis(3_500)));

        assertThat(itemOf(alice, started)).containsEntry("personName", "엄마");
    }

    @Test
    void malformedBeforeOrLimitIs400() {
        for (String query : List.of("before=yesterday", "before=2026-13-01T00:00:00Z", "limit=abc", "limit=1.5")) {
            assertThat(http.get().uri("/api/events?" + query).header(HttpHeaders.AUTHORIZATION, "Bearer " + alice)
                    .retrieve().toBodilessEntity().getStatusCode().value()).as(query).isEqualTo(400);
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void companionByServerIdResolvesAndHidesADeletedProfile() {
        // 5단계 동기화 이후 엣지는 등록된 사람을 서버 프로필 id 로 보낸다 (direct)
        String mom = register(alice, "엄마", detection(cameraA, "unknown-53", base.minusSeconds(100)));
        String fall = eventWithCompanions(cameraA, base, List.of(new EventRecord.Participant(11, 0, null, mom, true)));

        assertThat(((List<Map<String, Object>>) itemOf(alice, fall).get("companions")).get(0))
                .containsEntry("localId", mom).containsEntry("profileId", mom).containsEntry("personName", "엄마");

        http.delete().uri("/api/profiles/" + mom)
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + alice).retrieve().toBodilessEntity();
        // 삭제된 프로필(tombstone) id 는 내보내지 않는다 — 없는 사람으로 가는 링크가 생기지 않게
        assertThat(((List<Map<String, Object>>) itemOf(alice, fall).get("companions")).get(0))
                .containsEntry("profileId", null).containsEntry("personName", null);
    }

    @Test
    @SuppressWarnings("unchecked")
    void companionNamesFollowTheAsOfRuleAcrossAReuse() {
        register(alice, "엄마", detection(cameraA, "unknown-52", base.minusSeconds(100)));
        String before = eventWithCompanions(cameraA, base.minusSeconds(50),
                List.of(new EventRecord.Participant(11, 0, null, "unknown-52", false)));
        detection(cameraA, "unknown-52", base.minusSeconds(10));   // 재사용: 새 사람 X
        String after = eventWithCompanions(cameraA, base,
                List.of(new EventRecord.Participant(11, 0, null, "unknown-52", false)));

        assertThat(((List<Map<String, Object>>) itemOf(alice, before).get("companions")).get(0))
                .containsEntry("personName", "엄마");
        assertThat(((List<Map<String, Object>>) itemOf(alice, after).get("companions")).get(0))
                .containsEntry("personName", null).containsEntry("profileId", null);
    }

    @Test
    @SuppressWarnings("unchecked")
    void eachItemOfEveryPageGetsItsOwnCompanions() {
        String e1 = eventWithCompanions(cameraA, base.minusSeconds(3), List.of(new EventRecord.Participant(31, 0, null, null, false)));
        String e2 = eventWithCompanions(cameraA, base.minusSeconds(2), List.of(new EventRecord.Participant(32, 0, null, null, false),
                new EventRecord.Participant(42, 15, null, null, false)));
        String e3 = eventWithCompanions(cameraA, base.minusSeconds(1), List.of(new EventRecord.Participant(33, 16, null, null, false)));

        List<Map<String, Object>> first = feed(alice, "?limit=2");
        assertThat(ids(first)).containsExactly(e3, e2);
        assertThat((List<Map<String, Object>>) first.get(0).get("companions")).extracting(c -> c.get("classId"))
                .containsExactly(16);
        assertThat((List<Map<String, Object>>) first.get(1).get("companions")).extracting(c -> c.get("classId"))
                .containsExactly(0, 15);

        List<Map<String, Object>> next = feed(alice, "?limit=2&before=" + first.get(1).get("occurredAt"));
        assertThat(ids(next)).containsExactly(e1);
        assertThat((List<Map<String, Object>>) next.get(0).get("companions")).hasSize(1);
    }

    @Test
    void eventWithoutCompanionsHasAnEmptyList() {
        String fall = event(cameraA, FALL, base, null, "unknown-1");   // 구 엣지 또는 혼자 있던 장면

        assertThat(itemOf(alice, fall).get("companions")).isEqualTo(List.of());
    }

    @Test
    void companionsOfSomeoneElsesEventAreNeverReturned() {
        String bobsFall = eventWithCompanions(cameraB, base, List.of(new EventRecord.Participant(11, 0, null, "unknown-1", false)));

        assertThat(feedStore.companions(userId(aliceName), List.of(bobsFall))).isEmpty();
        assertThat(feedStore.companions(userId(bobName), List.of(bobsFall))).containsKey(bobsFall);
    }

    @Test
    @SuppressWarnings("unchecked")
    void clipLinksAppearOnceTheClipArrives() {
        String withClip = event(cameraA, FALL, base, "넘어짐", null);
        String withoutClip = event(cameraA, FALL, base.minusSeconds(1), "넘어짐", null);
        clips.upsert(new ClipRecord(withClip, cameraA, "clips/" + withClip + ".mp4", "video/mp4", 1234,
                base.minusSeconds(5), base.plusSeconds(5), base, 1280, 720, 15, false,
                "keyframes/" + withClip + ".jpg"));

        List<Map<String, Object>> feed = feed(alice, "");
        Map<String, Object> clip = (Map<String, Object>) feed.get(0).get("clip");
        assertThat(feed.get(0)).containsEntry("eventId", withClip);
        assertThat((String) clip.get("url")).contains("clips/" + withClip + ".mp4").contains("X-Amz-Signature");
        assertThat((String) clip.get("keyframeUrl")).contains("keyframes/" + withClip + ".jpg");
        assertThat(clip).containsEntry("contentType", "video/mp4");
        assertThat(Instant.parse((String) clip.get("eventTime"))).isEqualTo(base);
        assertThat(((Number) clip.get("playFromSec")).doubleValue()).isZero();   // 넘어짐 PRE 8 s > 클립 앞 5 s → 처음부터
        assertThat(feed.get(1)).containsEntry("eventId", withoutClip).containsEntry("clip", null);
    }

    /**
     * S2 재생 시작 위치: 대표·합친(extra) 이벤트 모두 자기 발생 시각 − PRE − 클립 시작. 체류 STARTED 3 s, ENDED·그 밖 8 s.
     * 클립 길이 이상이면 null. 사람별 목록·검색도 같은 결과 변환을 지난다(EventFeedService.toResult).
     */
    @Test
    @SuppressWarnings("unchecked")
    void playFromSecIsEachEventsOwnPreStart() {
        String started = event(cameraA, LOITERING, base, "배회", null);
        String ended = event(cameraA, LOITERING, base.plusSeconds(12), "배회 끝", null);
        String transit = event(cameraA, TRANSIT, base.plusMillis(9_500), "이동", null);
        String beyond = event(cameraA, TRANSIT, base.plusSeconds(40), "이동", null);
        jdbc.sql("update events set payload = cast(? as jsonb) where event_id = ?")
                .params("{\"phase\":\"LOITERING_PHASE_STARTED\"}", started).update();
        jdbc.sql("update events set payload = cast(? as jsonb) where event_id = ?")
                .params("{\"phase\":\"LOITERING_PHASE_ENDED\"}", ended).update();
        clips.upsert(new ClipRecord(started, cameraA, "clips/" + started + ".mp4", "video/mp4", 1234,
                base.minusSeconds(3), base.plusSeconds(27), base, 1280, 720, 15, false,
                "keyframes/" + started + ".jpg", List.of(ended, transit, beyond)));

        assertThat(playFrom(started)).isEqualTo(0.0);     // base − 3 − (base − 3)
        assertThat(playFrom(ended)).isEqualTo(7.0);       // base + 12 − 8 − (base − 3)
        assertThat(playFrom(transit)).isEqualTo(4.5);     // base + 9.5 − 8 − (base − 3)
        assertThat(((Map<String, Object>) itemOf(alice, beyond).get("clip")))
                .containsEntry("playFromSec", null);       // 35 s ≥ 클립 30 s
    }

    /**
     * 체류 단계·머문 시간(12-04, 대시보드 "자리 떠남 · N분 머묾"): LOITERING 만 phase(STARTED/ENDED — 숫자 저장·UNSPECIFIED·없음은
     * 렌더러와 같은 해석)와 dwellSec(payload dwell_sec). 다른 종류는 둘 다 null.
     */
    @Test
    void loiteringCarriesPhaseAndDwellOthersNull() {
        String ended = event(cameraA, LOITERING, base, "배회 끝", null);
        String endedNumeric = event(cameraA, LOITERING, base.minusSeconds(1), "배회 끝", null);
        String started = event(cameraA, LOITERING, base.minusSeconds(2), "배회", null);
        String unknownPhase = event(cameraA, LOITERING, base.minusSeconds(3), "배회", null);
        String fall = event(cameraA, FALL, base.minusSeconds(4), "넘어짐", null);
        String negative = event(cameraA, LOITERING, base.minusSeconds(5), "배회 끝", null);
        payload(ended, "{\"phase\":\"LOITERING_PHASE_ENDED\",\"dwell_sec\":192.5}");
        payload(endedNumeric, "{\"phase\":2,\"dwell_sec\":30}");
        payload(started, "{\"phase\":\"LOITERING_PHASE_STARTED\",\"dwell_sec\":3}");
        payload(unknownPhase, "{\"phase\":\"LOITERING_PHASE_UNSPECIFIED\"}");
        payload(fall, "{\"phase\":\"LOITERING_PHASE_ENDED\",\"dwell_sec\":9}");
        payload(negative, "{\"phase\":\"LOITERING_PHASE_ENDED\",\"dwell_sec\":-3}");   // 엣지 이상값(검토 N-5)

        assertThat(itemOf(alice, ended)).containsEntry("phase", "ENDED").containsEntry("dwellSec", 192.5);
        assertThat(itemOf(alice, endedNumeric)).containsEntry("phase", "ENDED").containsEntry("dwellSec", 30.0);
        assertThat(itemOf(alice, started)).containsEntry("phase", "STARTED").containsEntry("dwellSec", 3.0);
        assertThat(itemOf(alice, unknownPhase)).containsEntry("phase", "STARTED").containsEntry("dwellSec", null);
        assertThat(itemOf(alice, fall)).containsEntry("phase", null).containsEntry("dwellSec", null);
        assertThat(itemOf(alice, negative)).containsEntry("phase", "ENDED").containsEntry("dwellSec", null);
    }

    private void payload(String eventId, String json) {
        jdbc.sql("update events set payload = cast(? as jsonb) where event_id = ?").params(json, eventId).update();
    }

    @SuppressWarnings("unchecked")
    private double playFrom(String eventId) {
        return ((Number) ((Map<String, Object>) itemOf(alice, eventId).get("clip")).get("playFromSec")).doubleValue();
    }

    /**
     * V17 클립 연결(ClipHeader.extra_event_ids): 합쳐진 이벤트도 같은 클립 링크를 받는다 — eventTime 은 자기 발생 시각(재생 위치 =
     * 그 이벤트 − 클립 시작), 대표 프레임은 없다. 메타가 클립보다 늦게 와도 연결된다.
     */
    @Test
    @SuppressWarnings("unchecked")
    void mergedClipServesLinkedEventsAtTheirOwnPosition() {
        String rep = event(cameraA, LOITERING, base, "배회", null);
        String early = event(cameraA, TRANSIT, base.plusMillis(400), "이동", null);
        String late = "test-" + UUID.randomUUID();                              // 메타는 클립 뒤에 온다
        clips.upsert(new ClipRecord(rep, cameraA, "clips/" + rep + ".mp4", "video/mp4", 1234,
                base.minusSeconds(5), base.plusSeconds(5), base, 1280, 720, 15, false,
                "keyframes/" + rep + ".jpg", List.of(early, late)));
        assertThat(events.saveIfAbsent(new EventRecord(late, cameraA, TRANSIT, 1, 0, null, null, null, "이동",
                null, false, null, base.plusMillis(700), new byte[] {1}, List.of()))).isTrue();

        Map<String, Object> repClip = (Map<String, Object>) itemOf(alice, rep).get("clip");
        Map<String, Object> earlyClip = (Map<String, Object>) itemOf(alice, early).get("clip");
        Map<String, Object> lateClip = (Map<String, Object>) itemOf(alice, late).get("clip");
        assertThat(Instant.parse((String) repClip.get("eventTime"))).isEqualTo(base);
        assertThat((String) repClip.get("keyframeUrl")).contains("keyframes/" + rep + ".jpg");
        for (Map<String, Object> c : List.of(earlyClip, lateClip)) {
            assertThat((String) c.get("url")).contains("clips/" + rep + ".mp4");
            assertThat(Instant.parse((String) c.get("startTime"))).isEqualTo(base.minusSeconds(5));
            assertThat(c).containsEntry("keyframeUrl", null).containsEntry("contentType", "video/mp4");
        }
        assertThat(Instant.parse((String) earlyClip.get("eventTime"))).isEqualTo(base.plusMillis(400));
        assertThat(Instant.parse((String) lateClip.get("eventTime"))).isEqualTo(base.plusMillis(700));
        assertThat(ids(feed(alice, ""))).containsExactly(late, early, rep);   // 연결이 피드 행을 늘리지 않는다
    }

    /**
     * 재전송은 연결을 그 헤더 목록으로 바꾼다(멱등). 자기 클립이 있는 이벤트는 연결보다 자기 클립. 다른 카메라 기기가 적은 연결은
     * 무시한다(event_id 는 엣지가 정하는 문자열 — 남의 영상이 내 이벤트에 붙지 않게).
     */
    @Test
    @SuppressWarnings("unchecked")
    void retransmissionReplacesLinksOwnClipWinsAndForeignLinksAreIgnored() {
        String rep = event(cameraA, FALL, base, "넘어짐", null);
        String dropped = event(cameraA, FALL, base.minusSeconds(1), "넘어짐", null);
        String kept = event(cameraA, FALL, base.minusSeconds(2), "넘어짐", null);
        String self = event(cameraA, FALL, base.minusSeconds(3), "넘어짐", null);
        clips.upsert(clipOf(self, cameraA, List.of()));
        clips.upsert(clipOf(rep, cameraA, List.of(dropped, kept, self)));
        clips.upsert(clipOf(rep, cameraA, List.of(kept, self)));                  // 재전송 — 목록이 바뀜
        clips.upsert(clipOf(rep, cameraA, List.of(kept, self)));                  // 같은 재전송 — 그대로
        String bobsClip = "test-" + UUID.randomUUID();
        clips.upsert(clipOf(bobsClip, cameraB, List.of(dropped)));               // 카메라 B 기기가 A 의 이벤트를 적음

        assertThat(jdbc.sql("select event_id from clip_event_links where clip_event_id = ? order by event_id")
                .param(rep).query(String.class).list()).containsExactlyInAnyOrder(kept, self);
        assertThat(itemOf(alice, dropped)).containsEntry("clip", null);
        assertThat((String) ((Map<String, Object>) itemOf(alice, kept).get("clip")).get("url"))
                .contains("clips/" + rep + ".mp4");
        assertThat((String) ((Map<String, Object>) itemOf(alice, self).get("clip")).get("url"))
                .contains("clips/" + self + ".mp4");
    }

    private static ClipRecord clipOf(String eventId, String cameraId, List<String> extra) {
        return new ClipRecord(eventId, cameraId, "clips/" + eventId + ".mp4", "video/mp4", 1, null, null, null,
                null, null, null, false, null, extra);
    }

    /** 6-3 E: description = 렌더러 문장 — 이름(as-of)·동반·가구 위치가 들어가고, 이름이 바뀌면 바로 반영, 사람 첫 감지는 고정 문구. */
    @Test
    void descriptionIsTheServerRenderedSentence() {
        String fall = "test-" + UUID.randomUUID();
        assertThat(events.saveIfAbsent(new EventRecord(fall, cameraA, FALL, 1, 0, null, null, null,
                "track 21 (class 0, unknown profile unknown-0123456789abcdef) fell at (12, 34)", "unknown-7", false, null,
                base, new byte[] {1}, List.of(new EventRecord.Participant(2, 16, null, null, false)),
                List.of(new EventRecord.Place(57, null, 1))))).isTrue();
        String detected = unknownEvent(cameraA, base.minusSeconds(1), "unknown-8", false);

        assertThat(itemOf(alice, fall)).containsEntry("description", "등록되지 않은 사람이 소파 위에서 넘어졌다. 강아지가 함께 있었다.");
        assertThat(itemOf(alice, detected)).containsEntry("description", "등록되지 않은 사람이 감지되었다.");

        String candidate = unknownEvent(cameraA, base.minusSeconds(60), "unknown-7", false);   // 같은 로컬 id 의 감지
        register(alice, "엄마", candidate);
        assertThat(itemOf(alice, fall)).containsEntry("description", "엄마가 소파 위에서 넘어졌다. 강아지가 함께 있었다.");
    }

    /** 6-3 E 검토 공백: 배회·이동 문장, 삭제한 사람의 이름은 설명에서 빠짐, 검색 결과(byIds)도 같은 설명. */
    @Test
    void descriptionsCoverLoiteringTransitDeletedPeopleAndSearchResults() {
        String loitering = "test-" + UUID.randomUUID();
        assertThat(events.saveIfAbsent(new EventRecord(loitering, cameraA, 1, 1, 0, null, null, null, null, null, false,
                "{\"phase\":\"LOITERING_PHASE_ENDED\",\"dwell_sec\":400}", base, new byte[] {1}, List.of(),
                List.of(new EventRecord.Place(59, null, 1))))).isTrue();
        String transit = "test-" + UUID.randomUUID();
        assertThat(events.saveIfAbsent(new EventRecord(transit, cameraA, 3, 1, 15, null, null, null, null, null, false,
                "{\"end\":\"TRANSIT_END_SETTLED\"}", base.minusSeconds(1), new byte[] {1}, List.of(),
                List.of(new EventRecord.Place(60, null, 1))))).isTrue();
        String candidate = unknownEvent(cameraA, base.minusSeconds(120), "unknown-9", false);
        String fall = event(cameraA, FALL, base.minusSeconds(2), null, "unknown-9");
        String mom = register(alice, "엄마", candidate);

        assertThat(itemOf(alice, loitering)).containsEntry("description", "사람이 침대 위에서 오래 머문 뒤 자리를 떠났다.");
        assertThat(itemOf(alice, transit)).containsEntry("description", "고양이가 식탁 위로 이동해 멈췄다.");
        assertThat(itemOf(alice, fall)).containsEntry("description", "엄마가 넘어졌다.");
        assertThat(feedService.byIds(userId(aliceName), List.of(fall)))
                .singleElement().satisfies(r -> assertThat(r.description()).isEqualTo("엄마가 넘어졌다."));

        http.delete().uri("/api/profiles/" + mom).header(HttpHeaders.AUTHORIZATION, "Bearer " + alice)
                .retrieve().toBodilessEntity();
        assertThat(itemOf(alice, fall)).containsEntry("description", "등록되지 않은 사람이 넘어졌다.");   // 이름은 바로 빠진다
    }

    // ---------------------------------------------------------------- 6-3 D 설명 직접 수정

    @Test
    @SuppressWarnings("unchecked")
    void theOwnerCanReplaceADescription(CapturedOutput output) {
        String fall = event(cameraA, FALL, base, null, "unknown-1");

        ResponseEntity<Map> set = patchTag(alice, fall, "거실 소파 앞에서 할머니가 미끄러졌다");
        assertThat(set.getStatusCode().value()).isEqualTo(200);
        assertThat(set.getBody()).containsEntry("eventId", fall).containsEntry("description", "거실 소파 앞에서 할머니가 미끄러졌다");
        assertThat(itemOf(alice, fall)).containsEntry("description", "거실 소파 앞에서 할머니가 미끄러졌다");
        // 장부: text 무효화 + 세대 1 + 실패 0 (워커가 다시 임베딩)
        Map<String, Object> ledger = jdbc.sql("select text_indexed_at, text_generation, attempts from event_index where event_id = ?")
                .param(fall).query().singleRow();
        assertThat(ledger).containsEntry("text_indexed_at", null).containsEntry("text_generation", 1L)
                .containsEntry("attempts", 0);
        assertThat(output).contains("event tag set for event " + fall).doesNotContain("미끄러졌다");   // 감사 로그 — 원문 없음

        Map<String, Object> replaced = patchTag(alice, fall, "현관 앞에서 할머니가 넘어졌다").getBody();   // 다시 고치기 = 교체
        assertThat(replaced).containsEntry("description", "현관 앞에서 할머니가 넘어졌다");
        assertThat(jdbc.sql("select count(*) from event_tag_overrides where event_id = ?").param(fall)
                .query(Integer.class).single()).isEqualTo(1);
        assertThat(jdbc.sql("select text_generation from event_index where event_id = ?").param(fall)
                .query(Long.class).single()).isEqualTo(2L);
        assertThat(output).doesNotContain("event tag reverted");
    }

    /** 남의 것·없는 것은 404(구분 없음), 렌더링 대상이 아닌 종류·빈 문장·200자 초과는 400 — 오류에 원문을 넣지 않는다. */
    @Test
    @SuppressWarnings("unchecked")
    void tagEditsAreIsolatedAndValidated() {
        String mine = event(cameraA, FALL, base, null, null);
        String bobs = event(cameraB, FALL, base, null, null);
        String detected = unknownEvent(cameraA, base.minusSeconds(1), "unknown-5", false);

        assertThat(patchTag(alice, bobs, "남의 것").getStatusCode().value()).isEqualTo(404);
        assertThat(patchTag(alice, "no-such-event", "없음").getStatusCode().value()).isEqualTo(404);
        assertThat(jdbc.sql("select count(*) from event_tag_overrides where event_id = ?").param(bobs)
                .query(Integer.class).single()).isZero();
        assertThat(patchTag(alice, detected, "감지").getStatusCode().value()).isEqualTo(400);
        for (String blank : new String[] {"", "   ", "\u00a0\u200b", "\u3164"}) {
            assertThat(patchTag(alice, mine, blank).getStatusCode().value()).as("blank %s", blank.length()).isEqualTo(400);
        }
        String secret = "비밀".repeat(101);                                              // 202자
        ResponseEntity<Map> tooLong = patchTag(alice, mine, secret);
        assertThat(tooLong.getStatusCode().value()).isEqualTo(400);
        assertThat(String.valueOf(tooLong.getBody())).doesNotContain("비밀비밀");
        assertThat(patchTag(alice, mine, "가".repeat(200)).getStatusCode().value()).isEqualTo(200);   // 경계
        // 경계는 code point(= Postgres char_length): 이모지(보조 평면, UTF-16 2칸) 200개는 통과, 201개는 400
        assertThat(patchTag(alice, mine, "😀".repeat(200)).getStatusCode().value()).isEqualTo(200);
        assertThat(patchTag(alice, mine, "😀".repeat(201)).getStatusCode().value()).isEqualTo(400);
        assertThat(http.patch().uri("/api/events/" + mine + "/tag").header(HttpHeaders.AUTHORIZATION, "Bearer " + alice)
                .contentType(MediaType.APPLICATION_JSON).retrieve().toBodilessEntity().getStatusCode().value())
                .isEqualTo(400);                                                          // 본문 없음
    }

    /**
     * 되돌리기는 없다(사용자 결정 12-02): text 는 필수 문자열 — null·{}·키 오타·문자열이 아닌 값은 400 이고 수정본을 건드리지 않는다.
     */
    @Test
    void textMustBeAStringAndNothingReverts(CapturedOutput output) {
        String fall = event(cameraA, FALL, base, null, null);
        assertThat(patchTag(alice, fall, "지키고 싶은 설명").getStatusCode().value()).isEqualTo(200);
        long generation = jdbc.sql("select text_generation from event_index where event_id = ?").param(fall)
                .query(Long.class).single();

        for (Object body : List.of(java.util.Collections.singletonMap("text", null), Map.of(), Map.of("txt", "오타"),
                Map.of("text", 123), Map.of("text", true), Map.of("text", Map.of("nested", "x")), Map.of("text", List.of("a")))) {
            assertThat(patchBody(alice, fall, body).getStatusCode().value()).as("body %s", body).isEqualTo(400);
        }
        // 깨진 JSON·배열 본문도 같은 ProblemDetail 400(재검토 N-3) — 상세에 입력 조각이 없다
        for (String raw : new String[] {"{\"text\": \"비밀문장", "[\"비밀문장\"]"}) {
            ResponseEntity<Map> res = http.patch().uri("/api/events/" + fall + "/tag")
                    .header(HttpHeaders.AUTHORIZATION, "Bearer " + alice).contentType(MediaType.APPLICATION_JSON)
                    .body(raw).retrieve().toEntity(Map.class);
            assertThat(res.getStatusCode().value()).as("raw %s", raw).isEqualTo(400);
            assertThat(res.getHeaders().getContentType()).isNotNull()
                    .satisfies(t -> assertThat(t.isCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON)).as("%s", t).isTrue());
            assertThat(res.getBody()).containsEntry("status", 400).containsKey("detail");
            assertThat(String.valueOf(res.getBody())).doesNotContain("비밀문장");
        }
        // 전역 처리라 다른 엔드포인트도 같은 모양(재검토 N-c) — 인증 전 경로인 로그인
        ResponseEntity<Map> login = http.post().uri("/api/auth/login").contentType(MediaType.APPLICATION_JSON)
                .body("{\"username\": \"비밀아이디").retrieve().toEntity(Map.class);
        assertThat(login.getStatusCode().value()).isEqualTo(400);
        assertThat(login.getHeaders().getContentType()).isNotNull()
                .satisfies(t -> assertThat(t.isCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON)).as("%s", t).isTrue());
        assertThat(login.getBody()).containsEntry("status", 400);
        assertThat(String.valueOf(login.getBody())).doesNotContain("비밀아이디");
        assertThat(itemOf(alice, fall)).containsEntry("description", "지키고 싶은 설명");   // 그대로
        assertThat(jdbc.sql("select count(*) from event_tag_overrides where event_id = ?").param(fall)
                .query(Integer.class).single()).isEqualTo(1);
        assertThat(jdbc.sql("select text_generation from event_index where event_id = ?").param(fall)
                .query(Long.class).single()).isEqualTo(generation);                       // 장부도 그대로
        assertThat(output).doesNotContain("event tag reverted");
    }

    /**
     * 검토 nit(= 중복 요청 계획 B1): 바뀐 게 없는 수정(같은 문장 다시 저장)은 200 + 같은 응답이지만 장부 세대·워커 깨우기·SSE·
     * 감사 로그를 건너뛴다 — 연타가 재색인·재조회를 부르지 않게.
     */
    @Test
    void unchangedTagEditsAreNoOps(CapturedOutput output) {
        String fall = event(cameraA, FALL, base, null, null);
        assertThat(patchTag(alice, fall, "같은 문장").getStatusCode().value()).isEqualTo(200);
        ResponseEntity<Map> again = patchTag(alice, fall, " 같은 문장 ");                    // 정규화하면 같다
        assertThat(again.getStatusCode().value()).isEqualTo(200);
        assertThat(again.getBody()).containsEntry("description", "같은 문장");
        assertThat(jdbc.sql("select text_generation from event_index where event_id = ?").param(fall)
                .query(Long.class).single()).isEqualTo(1L);                               // 두 번째는 세대 그대로
        assertThat(output.getOut().split("event tag set for event " + fall, -1)).hasSize(2);   // 감사 로그 1번

        assertThat(patchTag(alice, fall, "다른 문장").getStatusCode().value()).isEqualTo(200);
        assertThat(jdbc.sql("select text_generation from event_index where event_id = ?").param(fall)
                .query(Long.class).single()).isEqualTo(2L);
    }

    /** 운영자는 얼굴·이름 데이터에 접근하지 않는다(USER 전용, 다른 /api/events 와 같은 규칙). 쿠키 인증이면 CSRF 토큰 필요. */
    @Test
    void tagEditsNeedAUserAndTheCsrfTokenWithCookies() {
        String fall = event(cameraA, FALL, base, null, null);
        String admin = login("admin", ADMIN_PASSWORD);
        assertThat(patchTag(admin, fall, "운영자").getStatusCode().value()).isEqualTo(403);

        String cookie = AuthCookies.NAME + "=" + cookieValue(http.post().uri("/api/auth/login")
                .contentType(MediaType.APPLICATION_JSON).body(Map.of("username", aliceName, "password", PASSWORD))
                .retrieve().toEntity(Map.class), AuthCookies.NAME);
        String xsrf = cookieValue(http.get().uri("/api/auth/me").header(HttpHeaders.COOKIE, cookie)
                .retrieve().toEntity(Map.class), "XSRF-TOKEN");
        int without = http.patch().uri("/api/events/" + fall + "/tag").header(HttpHeaders.COOKIE, cookie)
                .contentType(MediaType.APPLICATION_JSON).body(Map.of("text", "쿠키만"))
                .retrieve().toBodilessEntity().getStatusCode().value();
        int with = http.patch().uri("/api/events/" + fall + "/tag").header(HttpHeaders.COOKIE, cookie + "; XSRF-TOKEN=" + xsrf)
                .header("X-XSRF-TOKEN", xsrf).contentType(MediaType.APPLICATION_JSON).body(Map.of("text", "토큰 있음"))
                .retrieve().toBodilessEntity().getStatusCode().value();

        assertThat(without).isEqualTo(403);
        assertThat(with).isEqualTo(200);
        assertThat(itemOf(alice, fall)).containsEntry("description", "토큰 있음");
    }

    /**
     * 검토 S-3(+ 재검토 should-fix 1·3): 프로필을 지우면 그 주인의 <b>모든 카메라</b>의 직접 고친 설명 중 그 이름이 든 것(부분 문자열 —
     * 서술형·호칭·앞붙임 포함, 참여자 기록과 무관)을 자동 문장으로 되돌리고 장부를 다시 인덱싱 대상으로 만든다. 다른 호칭(한계)·남의
     * 카메라는 그대로. 감사 로그에 문장·이름 없음.
     */
    @Test
    void deletingAProfileRevertsDescriptionsThatNameIt(CapturedOutput output) {
        String cameraA2 = "cam-a2-" + UUID.randomUUID();
        own(aliceName, cameraA2);
        String mom = register(alice, "엄마", unknownEvent(cameraA, base.minusSeconds(120), "unknown-9", false));
        String named = event(cameraA, FALL, base, null, null);
        String withParticles = event(cameraA, FALL, base.minusSeconds(1), null, null);
        String partOfAWord = event(cameraA, FALL, base.minusSeconds(2), null, null);
        String alias = event(cameraA, FALL, base.minusSeconds(3), null, null);
        String otherCamera = event(cameraA2, FALL, base.minusSeconds(4), null, null);
        String bobs = event(cameraB, FALL, base, null, null);
        Object template = itemOf(alice, named).get("description");
        for (String[] edit : new String[][] {{named, "엄마가 소파 앞에서 미끄러졌다"}, {withParticles, "아빠가 엄마한테도 갔다"},
                {partOfAWord, "엄마친구가 넘어졌다"}, {alias, "어머니가 넘어졌다"}, {otherCamera, "우리엄마였다"}}) {
            assertThat(patchTag(alice, edit[0], edit[1]).getStatusCode().value()).isEqualTo(200);
        }
        assertThat(patchTag(bob, bobs, "엄마가 넘어졌다").getStatusCode().value()).isEqualTo(200);

        assertThat(http.delete().uri("/api/profiles/" + mom).header(HttpHeaders.AUTHORIZATION, "Bearer " + alice)
                .retrieve().toBodilessEntity().getStatusCode().value()).isEqualTo(204);

        for (String reverted : List.of(named, withParticles, partOfAWord, otherCamera)) {
            assertThat(itemOf(alice, reverted)).as(reverted).containsEntry("description", template);
            assertThat(generationOf(reverted)).as(reverted).isEqualTo(2L);   // 워커가 다시 임베딩(이름 든 벡터를 덮어씀)
        }
        assertThat(itemOf(alice, alias)).containsEntry("description", "어머니가 넘어졌다");     // 한계: 다른 호칭은 못 찾는다
        assertThat(generationOf(alias)).isEqualTo(1L);
        assertThat(itemOf(bob, bobs)).containsEntry("description", "엄마가 넘어졌다");          // 남의 계정
        assertThat(output).contains("event tag reverted for event " + named + " (named a deleted profile)")
                .contains("event tag reverted for event " + otherCamera + " (named a deleted profile)")
                .doesNotContain("미끄러졌다").doesNotContain("엄마가").doesNotContain("우리엄마");
    }

    /** 재검토 should-fix 1: 삭제 경로 판정 — 2자 이상은 부분 문자열(서술형·호칭·앞붙임·복수), 1자는 검색의 낱말 규칙. */
    @Test
    void erasureMatchingIsLooserThanSearchForNamesOfTwoOrMoreCharacters() {
        for (String text : List.of("엄마다", "엄마였다", "엄마야 괜찮아?", "엄마에 대해", "엄마네 집", "엄마들이 왔다", "우리엄마가 넘어짐",
                "울엄마", "엄마친구")) {
            assertThat(EventTagService.namesForErasure(text, "엄마")).as(text).isTrue();
        }
        for (String text : List.of("지수씨가 넘어졌다", "지수님이 앉았다", "지수랑지수")) {
            assertThat(EventTagService.namesForErasure(text, "지수")).as(text).isTrue();
        }
        assertThat(EventTagService.namesForErasure("JISU fell", "jisu")).isTrue();
        assertThat(EventTagService.namesForErasure("어머니가 넘어졌다", "엄마")).isFalse();     // 한계: 다른 호칭
        assertThat(EventTagService.namesForErasure("엄 마가 넘어졌다", "엄마")).isFalse();      // 한계: 띄어쓰기 변형
        // 1자 이름은 낱말 규칙(부분 문자열이면 거의 모든 문장이 걸린다)
        assertThat(EventTagService.namesForErasure("민이 넘어졌다", "민")).isTrue();
        assertThat(EventTagService.namesForErasure("민트색 컵이 떨어졌다", "민")).isFalse();
        assertThat(EventTagService.namesForErasure("엄마", " ")).isFalse();
        assertThat(EventTagService.namesForErasure(null, "엄마")).isFalse();
    }

    /**
     * 같은 주인의 살아 있는 프로필이 같은 이름(nameKey — 대소문자 무시, 다른 카메라여도)이면 그 이름은 지워진 정보가 아니다 — 수정본을
     * 건드리지 않는다. 그 프로필까지 지우면 그때 되돌린다.
     */
    @Test
    void aRemainingProfileWithTheSameNameKeepsDescriptionsUntilItIsDeletedToo() {
        String cameraA2 = "cam-a2-" + UUID.randomUUID();
        own(aliceName, cameraA2);
        String first = register(alice, "Jisu", unknownEvent(cameraA, base.minusSeconds(120), "unknown-9", false));
        String second = register(alice, " jisu", unknownEvent(cameraA2, base.minusSeconds(121), "unknown-10", false));
        String fall = event(cameraA, FALL, base, null, null);
        Object template = itemOf(alice, fall).get("description");
        assertThat(patchTag(alice, fall, "Jisu fell near the sofa").getStatusCode().value()).isEqualTo(200);

        assertThat(http.delete().uri("/api/profiles/" + first).header(HttpHeaders.AUTHORIZATION, "Bearer " + alice)
                .retrieve().toBodilessEntity().getStatusCode().value()).isEqualTo(204);
        assertThat(itemOf(alice, fall)).containsEntry("description", "Jisu fell near the sofa");
        assertThat(generationOf(fall)).isEqualTo(1L);

        assertThat(http.delete().uri("/api/profiles/" + second).header(HttpHeaders.AUTHORIZATION, "Bearer " + alice)
                .retrieve().toBodilessEntity().getStatusCode().value()).isEqualTo(204);
        assertThat(itemOf(alice, fall)).containsEntry("description", template);
        assertThat(generationOf(fall)).isEqualTo(2L);
    }

    /** 재검토 S-2: 남의 계정에 같은 이름의 살아 있는 프로필이 있어도 내 되돌리기는 막히지 않는다(주인 범위 검사). */
    @Test
    void anotherOwnersProfileWithTheSameNameDoesNotBlockTheRevert() {
        register(bob, "엄마", unknownEvent(cameraB, base.minusSeconds(120), "unknown-9", false));
        String mom = register(alice, "엄마", unknownEvent(cameraA, base.minusSeconds(121), "unknown-9", false));
        String fall = event(cameraA, FALL, base, null, null);
        Object template = itemOf(alice, fall).get("description");
        assertThat(patchTag(alice, fall, "엄마가 넘어졌다").getStatusCode().value()).isEqualTo(200);

        assertThat(http.delete().uri("/api/profiles/" + mom).header(HttpHeaders.AUTHORIZATION, "Bearer " + alice)
                .retrieve().toBodilessEntity().getStatusCode().value()).isEqualTo(204);

        assertThat(itemOf(alice, fall)).containsEntry("description", template);
    }

    /**
     * 재검토 S-1: 같은 주인이 다른 카메라의 같은 이름 프로필 둘을 겹쳐서 지워도 결과적으로 되돌린다. A 가 잠금을 쥔 채(상대가 아직
     * 살아 있어 건너뜀) 커밋을 미루는 동안 B 가 tombstone 을 쓰고 주인 잠금에서 기다린다 → A 커밋 → B 는 새 스냅샷으로 A 의 삭제를
     * 보고 되돌린다. 잠금이 없으면 B 도 A 를 "살아 있음" 으로 보고 건너뛰어 수정본이 남는다.
     */
    @Test
    void overlappingDeletionsOfSameNamedProfilesStillRevert() throws Exception {
        String cameraA2 = "cam-a2-" + UUID.randomUUID();
        own(aliceName, cameraA2);
        String p1 = register(alice, "엄마", unknownEvent(cameraA, base.minusSeconds(120), "unknown-9", false));
        String p2 = register(alice, "엄마", unknownEvent(cameraA2, base.minusSeconds(121), "unknown-10", false));
        String fall = event(cameraA, FALL, base, null, null);
        Object template = itemOf(alice, fall).get("description");
        assertThat(patchTag(alice, fall, "엄마가 넘어졌다").getStatusCode().value()).isEqualTo(200);
        long aliceId = userId(aliceName);

        AtomicReference<CompletableFuture<Void>> second = new AtomicReference<>();
        AtomicBoolean secondWaited = new AtomicBoolean();
        Throwable primary = null;
        try {
            tx.executeWithoutResult(status -> {
                profileService.delete(aliceId, p1);                              // p2 가 살아 있어 건너뜀, 주인 잠금 보유
                second.set(CompletableFuture.runAsync(() -> profileService.delete(aliceId, p2)));
                long until = System.nanoTime() + Duration.ofSeconds(10).toNanos();
                while (System.nanoTime() < until && !secondWaited.get()) {
                    // 두 int 키 advisory lock: classid = 첫 키(네임스페이스), objid = 둘째 키(주인), objsubid = 2
                    secondWaited.set(jdbc.sql("""
                                    select count(*) from pg_locks
                                    where locktype = 'advisory' and not granted and objsubid = 2
                                      and classid::bigint = :ns and objid::bigint = :owner""")
                            .param("ns", EventTagService.NAME_ERASURE_LOCK).param("owner", aliceId)
                            .query(Integer.class).single() > 0);
                    if (!secondWaited.get()) {
                        LockSupport.parkNanos(20_000_000L);
                    }
                }
            });
        } catch (Throwable t) {
            primary = t;
            throw t;
        } finally {
            CompletableFuture<Void> f = second.get();
            if (f != null) {
                // 람다가 실패해도 두 번째 삭제를 끝까지 기다려 다음 테스트에 새지 않게. 이 기다림의 실패가 원래 실패를 가리지 않게
                // 원래 예외가 있으면 거기에 덧붙인다
                try {
                    f.get(10, TimeUnit.SECONDS);
                } catch (Exception e) {
                    if (primary == null) {
                        throw e;
                    }
                    primary.addSuppressed(e);
                }
            }
        }

        // 겹침을 실제로 관측했어야 이 테스트가 경합을 검증한 것이다(부하로 관측 못 하면 통과가 아니라 실패)
        assertThat(secondWaited).as("second deletion waited on the owner lock").isTrue();
        assertThat(itemOf(alice, fall)).containsEntry("description", template);
        assertThat(generationOf(fall)).isEqualTo(2L);
    }

    /** 태그 수정은 포기한 이벤트도 되살린다(입력이 바뀌었으니 예전 실패는 근거가 아니다). */
    @Test
    void editingATagRevivesAGivenUpEvent() {
        String fall = event(cameraA, FALL, base, null, null);
        jdbc.sql("insert into event_index (event_id, attempts, text_generation) values (?, 5, 3)").param(fall).update();

        assertThat(patchTag(alice, fall, "다시 시도할 문장").getStatusCode().value()).isEqualTo(200);

        Map<String, Object> ledger = jdbc.sql("select attempts, text_generation from event_index where event_id = ?")
                .param(fall).query().singleRow();
        assertThat(ledger).containsEntry("attempts", 0).containsEntry("text_generation", 4L);
    }

    @Test
    void unknownDetectedEventCarriesItsSnapshotInsteadOfAClip() {
        int unknownType = EventType.EVENT_TYPE_UNKNOWN_DETECTED.getNumber();
        String stored = unknownEvent(cameraA, base, "unknown-60", true);
        String pending = unknownEvent(cameraA, base.minusSeconds(1), "unknown-61", false);   // 사진 업로드 전
        String absent = unknownEvent(cameraA, base.minusSeconds(2), "unknown-63", false);    // 엣지가 사진을 안 보냄
        jdbc.sql("update unknowns set snapshot_status = 'absent' where event_id = ?").param(absent).update();
        String bobs = unknownEvent(cameraB, base, "unknown-62", true);

        Map<String, Object> item = itemOf(alice, stored);
        assertThat(item).containsEntry("type", "UNKNOWN_DETECTED").containsEntry("typeCode", unknownType)
                .containsEntry("clip", null);
        assertThat((String) item.get("snapshotUrl")).contains("snapshots/" + stored + ".jpg").contains("X-Amz-Signature");
        assertThat(itemOf(alice, pending)).containsEntry("snapshotUrl", null);
        assertThat(itemOf(alice, absent)).containsEntry("snapshotUrl", null).containsEntry("clip", null);

        // 심층 방어: 같은 event_id 의 감지 행이 다른 카메라 것이면 사진을 붙이지 않는다(event_id 는 엣지가 정하는 문자열)
        String mismatched = save(cameraA, unknownType, 0, base.minusSeconds(3), null, "unknown-64");
        float[] embedding = new float[512];
        embedding[0] = 1f;
        unknowns.insertIfAbsent(new UnknownDetection(mismatched, cameraB, "unknown-64", base, embedding, -1f, null));
        jdbc.sql("update unknowns set snapshot_status = 'stored', snapshot_key = ? where event_id = ?")
                .params("snapshots/" + mismatched + ".jpg", mismatched).update();
        assertThat(itemOf(alice, mismatched)).containsEntry("snapshotUrl", null);
        // 남의 사진 링크는 피드에 절대 없다
        assertThat(ids(feed(alice, ""))).doesNotContain(bobs);
        assertThat((String) itemOf(bob, bobs).get("snapshotUrl")).contains("snapshots/" + bobs + ".jpg");
    }

    @Test
    void deletedPersonsUnknownDetectionsLeaveTheFeedButTheirOtherEventsStay() {
        // 사용자 결정(12-01): 사람을 지우면 그 사람의 정체성 이벤트(UNKNOWN_DETECTED)는 피드에서 빠진다(사진은 DetectionEraser 가 지움)
        String momsDetection = unknownEvent(cameraA, base.minusSeconds(100), "unknown-70", false);
        String mom = register(alice, "엄마", momsDetection);
        String fall = event(cameraA, FALL, base, "넘어짐", "unknown-70");
        String stranger = unknownEvent(cameraA, base.minusSeconds(50), "unknown-71", false);
        assertThat(ids(feed(alice, ""))).contains(momsDetection, fall, stranger);
        assertThat(itemOf(alice, fall)).containsEntry("personName", "엄마");
        long unreadBefore = unreadCount(alice);

        http.delete().uri("/api/profiles/" + mom).header(HttpHeaders.AUTHORIZATION, "Bearer " + alice)
                .retrieve().toBodilessEntity();

        assertThat(ids(feed(alice, ""))).contains(fall, stranger).doesNotContain(momsDetection);
        assertThat(itemOf(alice, fall)).containsEntry("personName", null);   // 사건 기록은 남고 이름만 빠진다
        assertThat(unreadCount(alice)).isEqualTo(unreadBefore - 1);
        assertThat(seenIds(alice, List.of(momsDetection))).isEqualTo(404);   // 피드에 없는 항목 = 없는 항목
        // 검색 결과 표시(byIds — 피드와 같은 SQL)에서도 빠진다
        assertThat(feedStore.byIds(userId(aliceName), List.of(momsDetection, fall))).extracting(EventFeedStore.FeedRow::eventId)
                .containsExactly(fall);
        // 감지 행은 남는다(as-of 근거) — 같은 로컬 id 의 나중 이벤트가 더 오래된 링크로 되돌아가지 않는다
        assertThat(jdbc.sql("select count(*) from unknowns where event_id = ?").param(momsDetection)
                .query(Integer.class).single()).isEqualTo(1);
    }

    @Test
    void pagingWithBefore() {
        String newest = event(cameraA, FALL, base, null, null);
        String middle = event(cameraA, FALL, base.minusSeconds(1), null, null);
        String oldest = event(cameraA, FALL, base.minusSeconds(2), null, null);

        List<Map<String, Object>> first = feed(alice, "?limit=2");
        assertThat(ids(first)).containsExactly(newest, middle);
        String cursor = (String) first.get(1).get("occurredAt");
        assertThat(ids(feed(alice, "?limit=2&before=" + cursor))).containsExactly(oldest);
    }

    /**
     * 복합 커서(S5): 같은 밀리초의 이벤트 3개가 페이지 경계에 걸려도 (occurredAt, eventId) 를 넘기면 빠지거나 겹치지 않는다.
     * 같은 상황에서 이전 계약(before 만)은 경계 밀리초의 나머지를 건너뛴다 — 그 동작도 그대로(하위 호환).
     */
    @Test
    void compositeCursorPagesThroughEventsSharingAMillisecond() {
        String older = event(cameraA, FALL, base.minusSeconds(1), null, null);
        List<String> tied = List.of(event(cameraA, FALL, base, null, null), event(cameraA, FALL, base, null, null),
                event(cameraA, FALL, base, null, null));
        List<String> tiedDesc = tied.stream().sorted(java.util.Comparator.reverseOrder()).toList();

        List<Object> seen = new java.util.ArrayList<>();
        String query = "?limit=2";
        for (int page = 0; page < 4; page++) {
            List<Map<String, Object>> items = feed(alice, query);
            if (items.isEmpty()) {
                break;
            }
            seen.addAll(ids(items));
            Map<String, Object> last = items.get(items.size() - 1);
            query = "?limit=2&before=" + last.get("occurredAt") + "&beforeId=" + last.get("eventId");
        }
        assertThat(seen).containsExactly(tiedDesc.get(0), tiedDesc.get(1), tiedDesc.get(2), older);

        List<Map<String, Object>> first = feed(alice, "?limit=2");
        assertThat(ids(feed(alice, "?limit=2&before=" + first.get(1).get("occurredAt"))))
                .containsExactly(older);                                        // 이전 계약: tiedDesc[2] 건너뜀
    }

    /**
     * 같은 도착 접기의 사람별 목록(검토 S-1): 접는 STARTED 도 그 사람 목록에 있을 때만 SETTLED 를 숨긴다. 재식별 차이로 STARTED 가
     * 다른 사람(여기선 미등록 unknown-71)이면 엄마 목록에 SETTLED 가 남는다(전체 피드에서는 그대로 접힌다).
     */
    @Test
    void personListFoldsOnlyWhenTheStartedIsTheirsToo() {
        String mom = register(alice, "엄마", detection(cameraA, "unknown-70", base.minusSeconds(100)));
        String process = cameraA + "-" + base.toEpochMilli();
        long j = base.toEpochMilli();
        String settledSame = edgeEvent(process + "-0", TRANSIT, 4, base.minusSeconds(40), j - 40_000,
                "{\"end\":\"TRANSIT_END_SETTLED\"}", "unknown-70");
        String startedSame = edgeEvent(process + "-1", LOITERING, 4, base.minusSeconds(40), j - 38_000, "{}", "unknown-70");
        String settledOther = edgeEvent(process + "-2", TRANSIT, 5, base.minusSeconds(20), j - 20_000,
                "{\"end\":\"TRANSIT_END_SETTLED\"}", "unknown-70");
        String startedOther = edgeEvent(process + "-3", LOITERING, 5, base.minusSeconds(20), j - 18_000, "{}", "unknown-71");

        List<Map<String, Object>> momList = feed(alice, "?profileId=" + mom);
        assertThat(ids(momList)).containsExactly(settledOther, startedSame);
        assertThat(momList).allSatisfy(e -> assertThat(e).containsEntry("foldedInto", null));   // 목록에 보이면 그 목록 기준 접히지 않음
        assertThat(ids(feed(alice, ""))).contains(startedSame, startedOther).doesNotContain(settledSame, settledOther);
    }

    /**
     * 단건 조회 GET /api/events/{id}(검토 S-4): 내 것만. 남의 이벤트·없는 id·너무 긴 id·삭제된 사람의 UNKNOWN_DETECTED 는 모두 같은
     * 404(구분 없음 — 존재를 흘리지 않는다).
     */
    @Test
    void singleEventIsOwnerScopedAndHidesErasedPeople() {
        String mine = event(cameraA, FALL, base, "넘어짐", null);
        String bobs = event(cameraB, FALL, base, "넘어짐", null);
        String detected = unknownEvent(cameraA, base.minusSeconds(5), "unknown-80", true);
        String person = register(alice, "지우", detected);

        assertThat(getOne(alice, mine).getStatusCode().value()).isEqualTo(200);
        assertThat(getOne(bob, bobs).getStatusCode().value()).isEqualTo(200);
        assertThat(getOne(alice, detected).getStatusCode().value()).isEqualTo(200);

        ResponseEntity<Map> foreign = getOne(alice, bobs);
        ResponseEntity<Map> missing = getOne(alice, "test-" + UUID.randomUUID());
        ResponseEntity<Map> tooLong = getOne(alice, "x".repeat(129));
        assertThat(List.of(foreign, missing, tooLong, getOne(bob, mine)))
                .allSatisfy(r -> assertThat(r.getStatusCode().value()).isEqualTo(404));
        // 본문도 같다 — 어느 경우인지 흘리지 않는다
        assertThat(missing.getBody().get("detail")).isEqualTo(foreign.getBody().get("detail")).isEqualTo("event not found");
        assertThat(tooLong.getBody().get("detail")).isEqualTo(foreign.getBody().get("detail"));

        assertThat(http.delete().uri("/api/profiles/" + person)
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + alice).retrieve().toBodilessEntity()
                .getStatusCode().value()).isEqualTo(204);
        ResponseEntity<Map> erased = getOne(alice, detected);
        assertThat(erased.getStatusCode().value()).isEqualTo(404);
        assertThat(erased.getBody().get("detail")).isEqualTo("event not found");
    }

    private ResponseEntity<Map> getOne(String token, String eventId) {
        return http.get().uri("/api/events/{id}", eventId).header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                .retrieve().toEntity(Map.class);
    }

    private String edgeEvent(String id, int type, int track, Instant at, long judgedMs, String payload, String localId) {
        assertThat(events.saveIfAbsent(new EventRecord(id, cameraA, type, track, 0, null, null, null, null, localId,
                false, payload, at, new byte[] {1}, List.of(), List.of(), judgedMs))).isTrue();
        return id;
    }

    @Test
    void personEventsPageWithTheCompositeCursor() {
        String mom = register(alice, "엄마", detection(cameraA, "unknown-65", base.minusSeconds(100)));
        String a = event(cameraA, FALL, base.minusSeconds(20), "넘어짐", "unknown-65");
        String b = event(cameraA, FALL, base.minusSeconds(20), "넘어짐", "unknown-65");
        String high = a.compareTo(b) > 0 ? a : b;
        String low = high.equals(a) ? b : a;

        List<Map<String, Object>> first = feed(alice, "?profileId=" + mom + "&limit=1");
        assertThat(ids(first)).containsExactly(high);
        assertThat(ids(feed(alice, "?profileId=" + mom + "&limit=1&before=" + first.get(0).get("occurredAt")
                + "&beforeId=" + high))).containsExactly(low);
    }

    @Test
    void beforeIdWithoutBeforeOrBlankIs400() {
        for (String query : List.of("beforeId=x", "before=" + base + "&beforeId=")) {
            assertThat(http.get().uri("/api/events?" + query).header(HttpHeaders.AUTHORIZATION, "Bearer " + alice)
                    .retrieve().toBodilessEntity().getStatusCode().value()).as(query).isEqualTo(400);
        }
    }

    @Test
    void feedIsForCameraOwnersOnly() {
        String admin = login("admin", ADMIN_PASSWORD);
        assertThat(http.get().uri("/api/events").header(HttpHeaders.AUTHORIZATION, "Bearer " + admin)
                .retrieve().toBodilessEntity().getStatusCode().value()).isEqualTo(403);
        assertThat(http.get().uri("/api/events").retrieve().toBodilessEntity().getStatusCode().value())
                .isEqualTo(401);
    }

    // ---------------------------------------------------------------- 읽음 지점 (4d-2c)

    @Test
    void eventsAreUnreadUntilSeen() {
        event(cameraA, FALL, base.minusSeconds(2), null, null);
        String e2 = event(cameraA, FALL, base.minusSeconds(1), null, null);
        assertThat(unreadCount(alice)).isEqualTo(2);
        assertThat(feed(alice, "")).allSatisfy(e -> assertThat(e).containsEntry("unread", true));

        assertThat(seen(alice, e2)).isEqualTo(204);   // 화면에 보인 가장 최신 항목
        assertThat(unreadCount(alice)).isZero();
        assertThat(feed(alice, "")).allSatisfy(e -> assertThat(e).containsEntry("unread", false));

        String e3 = event(cameraA, FALL, base, null, null);
        assertThat(unreadCount(alice)).isEqualTo(1);
        assertThat(feed(alice, "").get(0)).containsEntry("eventId", e3).containsEntry("unread", true);
    }

    @Test
    void lateArrivingOldEventIsStillUnread() {
        // 엣지가 끊긴 동안 쌓아 둔 "어제 일" 이 확인 뒤에 도착한다 — 발생 시각이 아니라 수신 시각으로 판단해야 안 놓친다
        String now = event(cameraA, FALL, base, null, null);
        seen(alice, now);

        String yesterday = event(cameraA, FALL, base.minus(1, ChronoUnit.DAYS), "어제 넘어짐", null);

        assertThat(unreadCount(alice)).isEqualTo(1);
        Map<String, Object> late = feed(alice, "").stream()
                .filter(e -> yesterday.equals(e.get("eventId"))).findFirst().orElseThrow();
        assertThat(late).containsEntry("unread", true);
    }

    @Test
    void seenMarkerNeverMovesBackwards() {
        String older = event(cameraA, FALL, base.minusSeconds(1), null, null);
        String newer = event(cameraA, FALL, base, null, null);
        seen(alice, newer);                                   // 노트북에서 끝까지 봄

        assertThat(seen(alice, older)).isEqualTo(204);        // 폰이 옛 화면 기준으로 늦게 보고
        assertThat(unreadCount(alice)).isZero();              // 뒤로 갔다면 newer 가 다시 안 읽음이 된다
    }

    @Test
    void seenMarkerIsPerUserAndScoped() {
        String bobs = event(cameraB, FALL, base, null, null);
        event(cameraA, FALL, base, null, null);

        assertThat(seen(alice, bobs)).isEqualTo(404);          // 남의 이벤트 — 없는 것과 같다
        assertThat(seen(alice, "no-such-event")).isEqualTo(404);
        assertThat(http.post().uri("/api/events/seen").header(HttpHeaders.AUTHORIZATION, "Bearer " + alice)
                .contentType(MediaType.APPLICATION_JSON).body(Map.of("lastEventId", ""))
                .retrieve().toBodilessEntity().getStatusCode().value()).isEqualTo(400);
        assertThat(unreadCount(alice)).isEqualTo(1);           // 실패한 호출은 지점을 옮기지 않았다

        seen(bob, bobs);
        assertThat(unreadCount(bob)).isZero();
        assertThat(unreadCount(alice)).isEqualTo(1);           // bob 이 본 것은 alice 와 무관
    }

    // ---------------------------------------------------------------- 읽음: 보여 준 항목 목록 (backlog 버그)

    @Test
    void lateArrivalBelowTheTopIsClearedOnceShown() {
        // 맨 위 항목(지금)을 받은 뒤에, 엣지 재연결로 어제 일이 도착한다 → 피드에서는 아래쪽이지만 수신은 더 늦다
        String top = event(cameraA, FALL, base, null, null);
        String backlog = event(cameraA, FALL, base.minus(1, ChronoUnit.DAYS), "어제 넘어짐", null);

        // 이전 방식(맨 위 1개)으로는 지점이 backlog 를 못 넘는다 — 화면에서 봐도 계속 안 읽음 (버그의 원인)
        assertThat(seenIds(alice, List.of(top))).isEqualTo(204);
        assertThat(unreadCount(alice)).isEqualTo(1);
        assertThat(unreadOf(alice, backlog)).isTrue();

        // 보여 준 항목들을 보내면 그중 가장 늦게 받은 것까지 간다
        assertThat(seenIds(alice, List.of(top, backlog))).isEqualTo(204);
        assertThat(unreadCount(alice)).isZero();
        assertThat(feed(alice, "")).allSatisfy(e -> assertThat(e).containsEntry("unread", false));
    }

    @Test
    void seenIdsNeverMoveTheMarkerBackwards() {
        String older = event(cameraA, FALL, base.minusSeconds(1), null, null);
        String newer = event(cameraA, FALL, base, null, null);
        seenIds(alice, List.of(older, newer));                     // 노트북에서 끝까지 봄

        assertThat(seenIds(alice, List.of(older))).isEqualTo(204);  // 폰이 옛 화면 기준으로 늦게 보고
        assertThat(unreadCount(alice)).isZero();
    }

    @Test
    void foreignAndUnknownIdsAreIgnoredButNotAlone() {
        String bobs = event(cameraB, FALL, base, null, null);
        String mine1 = event(cameraA, FALL, base.minusSeconds(1), null, null);
        String mine2 = event(cameraA, FALL, base, null, null);

        // 내 것이 하나도 없으면 404 — lastEventId 와 같은 규칙, 지점은 그대로
        assertThat(seenIds(alice, List.of(bobs, "no-such-event"))).isEqualTo(404);
        assertThat(unreadCount(alice)).isEqualTo(2);

        // 섞여 있으면 내 것만 반영 (남의 이벤트 수신 시각이 내 지점을 밀지 않는다)
        assertThat(seenIds(alice, List.of(bobs, "no-such-event", mine1))).isEqualTo(204);
        assertThat(unreadCount(alice)).isEqualTo(1);
        assertThat(unreadOf(alice, mine2)).isTrue();
        assertThat(unreadCount(bob)).isEqualTo(1);                  // bob 의 읽음과 무관

        // 이전 필드와 함께 오면 합친다
        assertThat(postSeen(alice, Map.of("lastEventId", mine2, "eventIds", List.of(mine1)))).isEqualTo(204);
        assertThat(unreadCount(alice)).isZero();
    }

    @Test
    void invalidSeenRequestsAreRejected() {
        event(cameraA, FALL, base, null, null);
        List<String> tooMany = java.util.stream.IntStream.range(0, 201).mapToObj(i -> "id-" + i).toList();
        java.util.ArrayList<String> withNull = new java.util.ArrayList<>();
        withNull.add(null);

        assertThat(postSeen(alice, Map.of())).isEqualTo(400);                          // 둘 다 없음
        assertThat(postSeen(alice, Map.of("eventIds", List.of()))).isEqualTo(400);     // 빈 목록
        assertThat(postSeen(alice, Map.of("eventIds", List.of(" ")))).isEqualTo(400);  // 빈 id
        assertThat(postSeen(alice, Map.of("eventIds", withNull))).isEqualTo(400);      // null id
        assertThat(postSeen(alice, Map.of("eventIds", tooMany))).isEqualTo(400);       // 200개 초과
        assertThat(unreadCount(alice)).isEqualTo(1);                                    // 아무것도 안 바뀜
    }

    @Test
    void seenLimitsAreInclusiveAndDuplicatesCountOnce() {
        String older = event(cameraA, FALL, base.minusSeconds(1), null, null);
        String newer = event(cameraA, FALL, base, null, null);
        String id128 = "x".repeat(128);
        String id129 = "x".repeat(129);

        // id 길이: 128자는 통과(없는 id 라 404), 129자는 400 — eventIds·lastEventId 둘 다
        assertThat(seenIds(alice, List.of(id128))).isEqualTo(404);
        assertThat(seenIds(alice, List.of(older, id129))).isEqualTo(400);
        assertThat(postSeen(alice, Map.of("lastEventId", id129))).isEqualTo(400);
        assertThat(unreadCount(alice)).isEqualTo(2);

        // 중복 id 는 한 번으로 친다
        assertThat(seenIds(alice, List.of(older, older))).isEqualTo(204);
        assertThat(unreadCount(alice)).isEqualTo(1);

        // 정확히 200개는 받는다
        List<String> exactly200 = new java.util.ArrayList<>(
                java.util.stream.IntStream.range(0, 199).mapToObj(i -> "id-" + i).toList());
        exactly200.add(newer);
        assertThat(seenIds(alice, exactly200)).isEqualTo(204);
        assertThat(unreadCount(alice)).isZero();
    }

    // ---------------------------------------------------------------- 사람별 이벤트 (GET /api/events?profileId=)

    @Test
    void personEventsListEveryAppearanceAsSubjectOrCompanionNewestFirst() {
        // 등록 근거인 UNKNOWN_DETECTED 자체는 목록에 없다 — "등록되지 않은 사람" 기록이라
        String detected = unknownEvent(cameraA, base.minusSeconds(100), "unknown-60", false);
        String mom = register(alice, "엄마", detected);
        String asSubject = event(cameraA, FALL, base.minusSeconds(30), "넘어짐", "unknown-60");
        String asCompanion = eventWithCompanions(cameraA, base.minusSeconds(20), List.of(
                new EventRecord.Participant(11, 0, null, "unknown-60", false)));
        event(cameraA, FALL, base.minusSeconds(10), "넘어짐", "unknown-61");      // 다른 사람
        eventOfClass(cameraA, 16, base.minusSeconds(5), "unknown-60");           // 개 — 사람 id 가 실려 와도 사람 아님

        List<Map<String, Object>> list = feed(alice, "?profileId=" + mom);
        assertThat(ids(list)).containsExactly(asCompanion, asSubject);
        // 피드와 같은 항목 모양 — 화면이 같은 카드를 쓴다
        assertThat(list.get(1)).containsEntry("personName", "엄마").containsEntry("type", "FALL")
                .containsKeys("clip", "companions", "unread", "description");
        assertThat(ids(feed(alice, ""))).contains(detected, asSubject, asCompanion);   // 전체 피드는 그대로
    }

    @Test
    void personEventsFollowTheAsOfRule() {
        String early = event(cameraA, FALL, base.minusSeconds(200), "넘어짐", "unknown-62");   // 감지보다 한참 앞 — 그 사람 아님
        String mom = register(alice, "엄마", detection(cameraA, "unknown-62", base.minusSeconds(100)));
        String during = event(cameraA, FALL, base.minusSeconds(50), "넘어짐", "unknown-62");
        detection(cameraA, "unknown-62", base.minusSeconds(10));                                // 번호 재사용: 새 사람 X
        String after = event(cameraA, FALL, base, "넘어짐", "unknown-62");

        assertThat(ids(feed(alice, "?profileId=" + mom))).containsExactly(during).doesNotContain(early, after);
    }

    @Test
    void personEventsPageWithBefore() {
        String mom = register(alice, "엄마", detection(cameraA, "unknown-63", base.minusSeconds(100)));
        String older = event(cameraA, FALL, base.minusSeconds(30), "넘어짐", "unknown-63");
        String newer = event(cameraA, FALL, base.minusSeconds(20), "넘어짐", "unknown-63");

        List<Map<String, Object>> first = feed(alice, "?profileId=" + mom + "&limit=1");
        assertThat(ids(first)).containsExactly(newer);
        String cursor = (String) first.get(0).get("occurredAt");
        assertThat(ids(feed(alice, "?profileId=" + mom + "&limit=1&before=" + cursor))).containsExactly(older);
    }

    @Test
    void personEventsAreOwnerScopedAndHideDeletedProfiles() {
        String mom = register(alice, "엄마", detection(cameraA, "unknown-64", base.minusSeconds(100)));
        event(cameraA, FALL, base, "넘어짐", "unknown-64");

        assertThat(personEventsStatus(bob, mom)).isEqualTo(404);                      // 남의 프로필 — 있는지도 알려 주지 않는다
        assertThat(personEventsStatus(alice, "p-" + UUID.randomUUID())).isEqualTo(404); // 없는 id
        assertThat(personEventsStatus(alice, " ")).isEqualTo(400);                    // 빈 값(공백)
        assertThat(personEventsStatus(alice, "x".repeat(65))).isEqualTo(400);         // 길이 상한

        http.delete().uri("/api/profiles/" + mom)
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + alice).retrieve().toBodilessEntity();
        assertThat(personEventsStatus(alice, mom)).isEqualTo(404);                    // 삭제(tombstone)
    }

    private int personEventsStatus(String token, String profileId) {
        return http.get().uri("/api/events?profileId=" + profileId)
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + token).retrieve().toBodilessEntity()
                .getStatusCode().value();
    }

    // ---------------------------------------------------------------- helpers

    /** 수신 경로가 남기는 후보 감지 행 (unknowns). */
    private String detection(String cameraId, String localId, Instant at) {
        String id = "test-" + UUID.randomUUID();
        float[] embedding = new float[512];
        embedding[0] = 1f;
        unknowns.insertIfAbsent(new UnknownDetection(id, cameraId, localId, at, embedding, -1f, null));
        return id;
    }

    private String register(String token, String name, String unknownEventId) {
        ResponseEntity<Map> res = http.post().uri("/api/profiles")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + token).contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("name", name, "unknownEventIds", List.of(unknownEventId))).retrieve().toEntity(Map.class);
        assertThat(res.getStatusCode().value()).as("register %s", res.getBody()).isEqualTo(201);
        return (String) res.getBody().get("profileId");
    }

    private int seenIds(String token, List<String> eventIds) {
        return postSeen(token, Map.of("eventIds", eventIds));
    }

    private int postSeen(String token, Map<String, Object> body) {
        return http.post().uri("/api/events/seen").header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                .contentType(MediaType.APPLICATION_JSON).body(body)
                .retrieve().toBodilessEntity().getStatusCode().value();
    }

    private boolean unreadOf(String token, String eventId) {
        return (Boolean) feed(token, "").stream().filter(e -> eventId.equals(e.get("eventId")))
                .findFirst().orElseThrow().get("unread");
    }

    private int seen(String token, String lastEventId) {
        return http.post().uri("/api/events/seen").header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                .contentType(MediaType.APPLICATION_JSON).body(Map.of("lastEventId", lastEventId))
                .retrieve().toBodilessEntity().getStatusCode().value();
    }

    private long unreadCount(String token) {
        ResponseEntity<Map> res = http.get().uri("/api/events/unread-count")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + token).retrieve().toEntity(Map.class);
        assertThat(res.getStatusCode().value()).isEqualTo(200);
        return ((Number) res.getBody().get("count")).longValue();
    }

    private String event(String cameraId, int type, Instant at, String description, String localId) {
        return save(cameraId, type, 0, at, description, localId);
    }

    private String eventOfClass(String cameraId, int classId, Instant at, String localId) {
        return save(cameraId, FALL, classId, at, null, localId);
    }

    private String save(String cameraId, int type, int classId, Instant at, String description, String localId) {
        String id = "test-" + UUID.randomUUID();
        assertThat(events.saveIfAbsent(new EventRecord(id, cameraId, type, 1, classId, null, null, null, description,
                localId, false, null, at, new byte[] {1}, List.of()))).isTrue();
        return id;
    }

    /** UnknownDetected 이벤트 + 같은 id 의 후보 감지 행. stored 면 수신 경로가 사진을 올린 뒤의 상태(snapshots/<id>.jpg). */
    private String unknownEvent(String cameraId, Instant at, String localId, boolean stored) {
        String id = save(cameraId, EventType.EVENT_TYPE_UNKNOWN_DETECTED.getNumber(), 0, at, null, localId);
        float[] embedding = new float[512];
        embedding[0] = 1f;
        unknowns.insertIfAbsent(new UnknownDetection(id, cameraId, localId, at, embedding, -1f, null));
        if (stored) {
            jdbc.sql("update unknowns set snapshot_status = 'stored', snapshot_key = ? where event_id = ?")
                    .params("snapshots/" + id + ".jpg", id).update();
        }
        return id;
    }

    private String eventWithCompanions(String cameraId, Instant at, List<EventRecord.Participant> companions) {
        String id = "test-" + UUID.randomUUID();
        assertThat(events.saveIfAbsent(new EventRecord(id, cameraId, FALL, 1, 0, null, null, null, null, null, false,
                null, at, new byte[] {1}, companions))).isTrue();
        return id;
    }

    @SuppressWarnings("rawtypes")
    private ResponseEntity<Map> patchTag(String token, String eventId, String text) {
        Map<String, Object> body = new HashMap<>();
        body.put("text", text);
        return patchBody(token, eventId, body);
    }

    @SuppressWarnings("rawtypes")
    private ResponseEntity<Map> patchBody(String token, String eventId, Object body) {
        return http.patch().uri("/api/events/" + eventId + "/tag").header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                .contentType(MediaType.APPLICATION_JSON).body(body).retrieve().toEntity(Map.class);
    }

    private static String cookieValue(ResponseEntity<?> res, String name) {
        String c = res.getHeaders().getOrEmpty(HttpHeaders.SET_COOKIE).stream()
                .filter(s -> s.startsWith(name + "=")).findFirst()
                .orElseThrow(() -> new AssertionError("no Set-Cookie " + name));
        int semi = c.indexOf(';');
        return c.substring(name.length() + 1, semi < 0 ? c.length() : semi);
    }

    private long generationOf(String eventId) {
        return jdbc.sql("select text_generation from event_index where event_id = ?").param(eventId).query(Long.class).single();
    }

    private long userId(String username) {
        return jdbc.sql("select id from users where username = ?").param(username).query(Long.class).single();
    }

    private Map<String, Object> itemOf(String token, String eventId) {
        return feed(token, "").stream().filter(e -> eventId.equals(e.get("eventId"))).findFirst().orElseThrow();
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> feed(String token, String query) {
        ResponseEntity<List> res = http.get().uri("/api/events" + query)
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + token).retrieve().toEntity(List.class);
        assertThat(res.getStatusCode().value()).as("feed %s", res.getBody()).isEqualTo(200);
        return res.getBody();
    }

    private static List<Object> ids(List<Map<String, Object>> feed) {
        return feed.stream().map(e -> e.get("eventId")).toList();
    }

    private String newUser() {
        String name = "u" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        assertThat(http.post().uri("/api/auth/signup").contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("username", name, "password", PASSWORD, "privacyConsent", true))
                .retrieve().toBodilessEntity().getStatusCode().value()).isEqualTo(201);
        return name;
    }

    private String login(String username, String password) {
        ResponseEntity<Map> res = http.post().uri("/api/auth/login").contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("username", username, "password", password)).retrieve().toEntity(Map.class);
        assertThat(res.getStatusCode().value()).as("login " + username).isEqualTo(200);
        return (String) res.getBody().get("access_token");
    }

    private void own(String username, String cameraId) {
        jdbc.sql("""
                        insert into cameras (camera_id, secret_hash, owner_id, claimed_at)
                        values (:camera, '{noop}unused', (select id from users where username = :user), now())
                        """)
                .param("camera", cameraId).param("user", username).update();
    }
}
