package com.spatialcam.server.stream;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.RestClient;

import io.grpc.stub.StreamObserver;

import com.spatialcam.edge.event.v1.Ack;
import com.spatialcam.edge.event.v1.EventDTO;
import com.spatialcam.edge.event.v1.EventType;
import com.spatialcam.edge.event.v1.UnknownData;
import com.spatialcam.server.TestcontainersConfiguration;
import com.spatialcam.server.clip.ClipStored;
import com.spatialcam.server.device.DeviceTestCredentials;
import com.spatialcam.server.event.EdgeEventGrpcService;
import com.spatialcam.server.event.EventTagService;
import com.spatialcam.server.profile.ProfileService;
import com.spatialcam.server.unknown.UnknownEvents;
import com.spatialcam.server.unknown.UnknownIngest;

/**
 * SSE 통합 테스트: 실제 Tomcat + Postgres, 실제 HTTP 스트림.
 *
 * <p>준비: alice 는 카메라 A, bob 은 카메라 B 를 소유하고 각자 스트림을 연다. 신호가 (1) 주인에게만 (2) 커밋된 뒤에만
 * 가는지, 그리고 세 발행 지점(프로필 변경 / Unknown 수신 / 스냅샷 저장)이 모두 연결돼 있는지 본다.
 * "안 온다" 는 짧은 대기(700 ms)로 확인한다 — 같은 대기 안에 주인에게는 온 것을 함께 보여 주어 대기가 충분했음을 뒷받침한다.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.grpc.server.port=0",
        "spatialcam.auth.admin-password=" + StreamTests.ADMIN_PASSWORD,
        "spatialcam.auth.jwt-secret=dGVzdC1qd3Qtc2VjcmV0LTAxMjM0NTY3ODlhYmNkZWY=",
        "spatialcam.stream.heartbeat-ms=300"
})
@Import({TestcontainersConfiguration.class, StreamTests.StaySignals.class})
class StreamTests {

    /** 발행된 StayEventRecorded 를 모은다 — "발행 자체가 없다" 를 단언하려고(SSE 침묵만으로는 잘못 발행돼도 통과). */
    @org.springframework.boot.test.context.TestConfiguration(proxyBeanMethods = false)
    static class StaySignals {
        final java.util.List<com.spatialcam.server.event.StayEventRecorded> seen = new java.util.concurrent.CopyOnWriteArrayList<>();

        @org.springframework.context.event.EventListener
        void on(com.spatialcam.server.event.StayEventRecorded e) {
            seen.add(e);
        }
    }

    @Autowired
    StaySignals staySignals;

    static final String ADMIN_PASSWORD = "stream-test-admin";
    static final String PASSWORD = "quiet-stream-river";
    static final Duration ARRIVES = Duration.ofSeconds(5);
    static final Duration SILENCE = Duration.ofMillis(700);

    @Value("${local.server.port}")
    int port;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    UnknownIngest ingest;

    @Autowired
    ApplicationEventPublisher publisher;

    @Autowired
    ProfileService profiles;

    @Autowired
    TransactionTemplate tx;

    @Autowired
    EdgeEventGrpcService grpc;

    @Autowired
    EventTagService tags;

    @Autowired
    com.spatialcam.server.event.EventStore events;

    private RestClient http;
    private String aliceName;
    private String alice;
    private String bob;
    private String cameraA;
    private String cameraB;

    @BeforeEach
    void setUp() {
        http = RestClient.builder().baseUrl("http://localhost:" + port)
                .defaultStatusHandler(HttpStatusCode::isError, (req, res) -> { }).build();
        aliceName = newUser();
        String bobName = newUser();
        alice = login(aliceName, PASSWORD);
        bob = login(bobName, PASSWORD);
        cameraA = "cam-a-" + UUID.randomUUID();
        cameraB = "cam-b-" + UUID.randomUUID();
        own(aliceName, cameraA);
        own(bobName, cameraB);
    }

    @Test
    void streamIsForCameraOwnersOnly() throws Exception {
        try (SseTestClient anonymous = SseTestClient.open(port, null);
             SseTestClient admin = SseTestClient.open(port, login("admin", ADMIN_PASSWORD))) {
            assertThat(anonymous.status).isEqualTo(401);
            assertThat(admin.status).isEqualTo(403);   // 운영자는 얼굴 데이터 신호도 받지 않는다
        }
    }

    @Test
    void streamResponseIsUnbufferedEventStream() throws Exception {
        try (SseTestClient s = SseTestClient.open(port, alice)) {
            assertThat(s.status).isEqualTo(200);
            assertThat(s.response.headers().firstValue("Content-Type")).hasValueSatisfying(
                    v -> assertThat(v).startsWith(MediaType.TEXT_EVENT_STREAM_VALUE));
            assertThat(s.response.headers().firstValue("X-Accel-Buffering")).hasValue("no");
            assertThat(s.awaitComment("connected", ARRIVES)).isTrue();
        }
    }

    @Test
    void profileChangeReachesOnlyTheOwner() throws Exception {
        try (SseTestClient a = SseTestClient.open(port, alice); SseTestClient b = SseTestClient.open(port, bob)) {
            String unknown = seedViaIngest(cameraA);
            a.awaitEvent(StreamBroadcaster.UNKNOWN_CREATED, ARRIVES);   // 앞선 신호는 비워 둔다

            ResponseEntity<Map> created = post(alice, "/api/profiles",
                    Map.of("name", "엄마", "unknownEventIds", List.of(unknown)));
            assertThat(created.getStatusCode().value()).isEqualTo(201);

            String data = a.awaitEvent(StreamBroadcaster.PROFILE_CHANGED, ARRIVES);
            assertThat(data).contains("\"profileId\":\"" + created.getBody().get("profileId") + "\"")
                    .contains("\"kind\":\"registered\"").contains("\"cameraId\":\"" + cameraA + "\"")
                    .doesNotContain("엄마");   // 내용(이름)은 싣지 않는다 — 식별자만
            assertThat(b.awaitEvent(StreamBroadcaster.PROFILE_CHANGED, SILENCE)).isNull();
        }
    }

    @Test
    void rolledBackChangeSendsNothing() throws Exception {
        long aliceId = jdbc.sql("select id from users where username = ?").param(aliceName).query(Long.class).single();
        try (SseTestClient a = SseTestClient.open(port, alice)) {
            String unknown = seedViaIngest(cameraA);
            a.awaitEvent(StreamBroadcaster.UNKNOWN_CREATED, ARRIVES);

            // 서비스는 트랜잭션 안에서 이벤트를 발행했지만, 바깥 트랜잭션이 롤백된다
            tx.executeWithoutResult(status -> {
                profiles.register(aliceId, "롤백", List.of(unknown));
                status.setRollbackOnly();
            });

            assertThat(a.awaitEvent(StreamBroadcaster.PROFILE_CHANGED, SILENCE)).isNull();
            assertThat(jdbc.sql("select count(*) from profiles where camera_id = ?").param(cameraA)
                    .query(Integer.class).single()).isZero();
        }
    }

    @Test
    void newUnknownReachesOnlyTheOwner() throws Exception {
        try (SseTestClient a = SseTestClient.open(port, alice); SseTestClient b = SseTestClient.open(port, bob)) {
            String unknown = seedViaIngest(cameraA);

            assertThat(a.awaitEvent(StreamBroadcaster.UNKNOWN_CREATED, ARRIVES))
                    .contains("\"eventId\":\"" + unknown + "\"");
            assertThat(b.awaitEvent(StreamBroadcaster.UNKNOWN_CREATED, SILENCE)).isNull();
        }
    }

    @Test
    void signalsFromUnclaimedCamerasGoNowhere() throws Exception {
        try (SseTestClient a = SseTestClient.open(port, alice); SseTestClient b = SseTestClient.open(port, bob)) {
            seedViaIngest("cam-unclaimed-" + UUID.randomUUID());

            assertThat(a.awaitEvent(StreamBroadcaster.UNKNOWN_CREATED, SILENCE)).isNull();
            assertThat(b.awaitEvent(StreamBroadcaster.UNKNOWN_CREATED, SILENCE)).isNull();
        }
    }

    @Test
    void snapshotStoredSignalReachesTheOwner() throws Exception {
        // 실제 업로드 경로(SnapshotMaterializer → 스토리지)는 UnknownIngestTests 가 검증한다. 여기서는 그 경로가 발행하는
        // 이벤트가 주인의 스트림까지 가는지만 본다 (스토리지 컨테이너 없이).
        try (SseTestClient a = SseTestClient.open(port, alice); SseTestClient b = SseTestClient.open(port, bob)) {
            String eventId = "test-" + UUID.randomUUID();
            publisher.publishEvent(new UnknownEvents.SnapshotStored(eventId, cameraA));

            assertThat(a.awaitEvent(StreamBroadcaster.UNKNOWN_UPDATED, ARRIVES))
                    .contains("\"eventId\":\"" + eventId + "\"");
            // 피드의 UNKNOWN_DETECTED 항목에 snapshotUrl 이 생겼다 — event.* 만 듣는 피드도 갱신되게 (클립 도착과 같은 신호)
            assertThat(a.awaitEvent(StreamBroadcaster.EVENT_UPDATED, ARRIVES))
                    .contains("\"eventId\":\"" + eventId + "\"");
            assertThat(b.awaitEvent(StreamBroadcaster.EVENT_UPDATED, SILENCE)).isNull();
        }
    }

    /**
     * 한 발행의 신호 묶음은 연결마다 한 task 에서 차례로 간다 — 순서가 뒤바뀌지 않는다(예전에는 신호마다 따로 넣어 전송 스레드 둘이
     * 순서를 바꿀 수 있었다 — snapshotStoredSignalReachesTheOwner 간헐 실패). 연달아 여러 번 발행해도 쌍마다 순서가 지켜지는지 본다.
     */
    @Test
    void signalsOfOnePublicationArriveInOrder() throws Exception {
        try (SseTestClient a = SseTestClient.open(port, alice)) {
            assertThat(a.awaitComment("connected", ARRIVES)).isTrue();
            List<String> ids = new ArrayList<>();
            for (int i = 0; i < 40; i++) {
                String eventId = "test-" + UUID.randomUUID();
                ids.add(eventId);
                publisher.publishEvent(new UnknownEvents.SnapshotStored(eventId, cameraA));
            }
            Map<String, List<String>> namesById = new HashMap<>();
            for (int i = 0; i < ids.size() * 2; i++) {
                String[] event = a.nextEvent(ARRIVES);
                assertThat(event).as("event %d", i).isNotNull();
                String id = ids.stream().filter(x -> event[1].contains("\"eventId\":\"" + x + "\"")).findFirst().orElseThrow();
                namesById.computeIfAbsent(id, k -> new ArrayList<>()).add(event[0]);
            }
            assertThat(namesById).hasSize(ids.size()).allSatisfy((id, names) -> assertThat(names)
                    .containsExactly(StreamBroadcaster.UNKNOWN_UPDATED, StreamBroadcaster.EVENT_UPDATED));
        }
    }

    @Test
    void newEventReachesOnlyTheOwner() throws Exception {
        try (SseTestClient a = SseTestClient.open(port, alice); SseTestClient b = SseTestClient.open(port, bob)) {
            String eventId = cameraA + "-" + UUID.randomUUID();   // 엣지 형식 — 서버가 접두어를 검사한다
            // 엣지가 SendMetadata 로 보낸 것과 같은 경로 (gRPC 서버의 전송 단계만 건너뜀 — 기기 인증 뒤의 Context 는 직접 넣는다)
            DeviceTestCredentials.runAs(cameraA, () -> grpc.sendMetadata(EventDTO.newBuilder().setEventId(eventId)
                    .setCameraId(cameraA).setType(EventType.EVENT_TYPE_FALL)
                    .setWallTimeUnixMs(System.currentTimeMillis()).build(), new NoopObserver()));

            assertThat(a.awaitEvent(StreamBroadcaster.EVENT_CREATED, ARRIVES))
                    .contains("\"eventId\":\"" + eventId + "\"").contains("\"type\":\"FALL\"");
            assertThat(b.awaitEvent(StreamBroadcaster.EVENT_CREATED, SILENCE)).isNull();
        }
    }

    /**
     * 같은 도착 접기(12-04): STARTED 의 event.created 는 folds 에 먼저 온 SETTLED 를, 늦게 온 SETTLED 의 event.created 는
     * foldedInto 에 STARTED 를 싣는다. 관계 없는 이벤트는 folds [] · foldedInto null.
     */
    @Test
    void eventCreatedCarriesTheArrivalFold() throws Exception {
        long j = System.currentTimeMillis() - 60_000;
        String process = cameraA + "-" + j;
        try (SseTestClient a = SseTestClient.open(port, alice)) {
            String settled = record(process + "-0", 3, 4, j, "{\"end\":\"TRANSIT_END_SETTLED\"}");
            assertThat(a.awaitEvent(StreamBroadcaster.EVENT_CREATED, ARRIVES))
                    .contains("\"eventId\":\"" + settled + "\"").contains("\"folds\":[]").contains("\"foldedInto\":null");
            String started = record(process + "-1", 1, 4, j + 2000, "{\"phase\":\"LOITERING_PHASE_STARTED\"}");
            assertThat(a.awaitEvent(StreamBroadcaster.EVENT_CREATED, ARRIVES))
                    .contains("\"eventId\":\"" + started + "\"").contains("\"folds\":[\"" + settled + "\"]");

            // 순서가 뒤집힌 경우(재연결 뒤 일괄 전송): STARTED 가 먼저
            String started2 = record(process + "-3", 1, 7, j + 12_000, "{}");
            a.awaitEvent(StreamBroadcaster.EVENT_CREATED, ARRIVES);
            String settled2 = record(process + "-2", 3, 7, j + 10_500, "{\"end\":1}");
            assertThat(a.awaitEvent(StreamBroadcaster.EVENT_CREATED, ARRIVES))
                    .contains("\"eventId\":\"" + settled2 + "\"").contains("\"foldedInto\":\"" + started2 + "\"");
        }
    }

    /**
     * 체류 카드 합치기(12-07): ENDED 의 event.created 는 folds 에 같은 체류(같은 카메라·episode_id)의 STARTED 를, ENDED 보다 늦게 온
     * STARTED 의 event.created 는 foldedInto 에 그 ENDED 를 싣는다. episode_id 가 없는 ENDED 는 folds [] — 새 신호 종류는 없다.
     */
    @Test
    void eventCreatedCarriesTheStayFold() throws Exception {
        long j = System.currentTimeMillis() - 600_000;
        String process = cameraA + "-" + j;
        try (SseTestClient a = SseTestClient.open(port, alice)) {
            String started = record(process + "-0", 1, 4, j, "{\"phase\":\"LOITERING_PHASE_STARTED\",\"episode_id\":\"ep-1\"}");
            assertThat(a.awaitEvent(StreamBroadcaster.EVENT_CREATED, ARRIVES))
                    .contains("\"eventId\":\"" + started + "\"").contains("\"folds\":[]").contains("\"foldedInto\":null");
            // handover 로 track 이 달라도 같은 episode 면 접힌다
            String ended = record(process + "-1", 1, 9, j + 60_000, "{\"phase\":\"LOITERING_PHASE_ENDED\",\"episode_id\":\"ep-1\"}");
            assertThat(a.awaitEvent(StreamBroadcaster.EVENT_CREATED, ARRIVES))
                    .contains("\"eventId\":\"" + ended + "\"").contains("\"folds\":[\"" + started + "\"]")
                    .contains("\"foldedInto\":null");

            // 순서가 뒤집힌 경우(재연결 뒤 일괄 전송): ENDED 가 먼저
            String ended2 = record(process + "-3", 1, 5, j + 200_000, "{\"phase\":2,\"episode_id\":\"ep-2\"}");
            assertThat(a.awaitEvent(StreamBroadcaster.EVENT_CREATED, ARRIVES))
                    .contains("\"eventId\":\"" + ended2 + "\"").contains("\"folds\":[]").contains("\"foldedInto\":null");
            String started2 = record(process + "-2", 1, 5, j + 100_000, "{\"episode_id\":\"ep-2\"}");
            assertThat(a.awaitEvent(StreamBroadcaster.EVENT_CREATED, ARRIVES))
                    .contains("\"eventId\":\"" + started2 + "\"").contains("\"folds\":[]")
                    .contains("\"foldedInto\":\"" + ended2 + "\"");

            // episode_id 가 없는 옛 엣지의 ENDED 는 아무것도 접지 않는다(앞의 STARTED 들이 섞여 들어가지 않는다)
            record(process + "-4", 1, 6, j + 300_000, "{\"phase\":\"LOITERING_PHASE_STARTED\"}");
            a.awaitEvent(StreamBroadcaster.EVENT_CREATED, ARRIVES);
            String bare = record(process + "-5", 1, 6, j + 400_000, "{\"phase\":\"LOITERING_PHASE_ENDED\"}");
            assertThat(a.awaitEvent(StreamBroadcaster.EVENT_CREATED, ARRIVES))
                    .contains("\"eventId\":\"" + bare + "\"").contains("\"folds\":[]").contains("\"foldedInto\":null");
        }
    }

    /**
     * 검토 N6: 끝난 체류의 STARTED 쪽 변화가 ENDED 카드의 표시를 바꾸면 그 ENDED 에도 event.updated — 늦게 온 SETTLED(ENDED 의
     * arrivedVia 가 생김)와 STARTED 의 설명 수정(ENDED 가 그 수정본을 보여 줌). ENDED 자신의 수정은 ENDED 하나만.
     */
    @Test
    void changesOnAFoldedStartAlsoSignalItsEndedCard() throws Exception {
        long j = System.currentTimeMillis() - 900_000;
        String process = cameraA + "-" + j;
        try (SseTestClient a = SseTestClient.open(port, alice)) {
            String started = record(process + "-1", 1, 4, j + 2000, stay("ep-n6", "LOITERING_PHASE_STARTED"));
            a.awaitEvent(StreamBroadcaster.EVENT_CREATED, ARRIVES);
            String ended = record(process + "-2", 1, 4, j + 60_000, stay("ep-n6", "LOITERING_PHASE_ENDED"));
            a.awaitEvent(StreamBroadcaster.EVENT_CREATED, ARRIVES);

            String settled = record(process + "-0", 3, 4, j, "{\"end\":\"TRANSIT_END_SETTLED\"}");
            String[] created = a.nextEvent(ARRIVES);
            assertThat(created[0]).isEqualTo(StreamBroadcaster.EVENT_CREATED);
            assertThat(created[1]).contains("\"eventId\":\"" + settled + "\"").contains("\"foldedInto\":\"" + started + "\"");
            String[] updated = a.nextEvent(ARRIVES);
            assertThat(updated[0]).isEqualTo(StreamBroadcaster.EVENT_UPDATED);
            assertThat(updated[1]).contains("\"eventId\":\"" + ended + "\"");

            publisher.publishEvent(new com.spatialcam.server.event.EventTagEdited(started, cameraA));
            assertThat(a.awaitEvent(StreamBroadcaster.EVENT_UPDATED, ARRIVES)).contains("\"eventId\":\"" + started + "\"");
            assertThat(a.awaitEvent(StreamBroadcaster.EVENT_UPDATED, ARRIVES)).contains("\"eventId\":\"" + ended + "\"");

            publisher.publishEvent(new com.spatialcam.server.event.EventTagEdited(ended, cameraA));
            assertThat(a.awaitEvent(StreamBroadcaster.EVENT_UPDATED, ARRIVES)).contains("\"eventId\":\"" + ended + "\"");
            assertThat(a.awaitEvent(StreamBroadcaster.EVENT_UPDATED, SILENCE)).isNull();
        }
    }

    /** 조각 도착 → 그 조각에 적힌 체류의 이벤트마다 event.updated(주인에게만). 다른 카메라의 같은 episode_id 는 건드리지 않는다. */
    @Test
    void segmentArrivalSignalsTheStayEventsUpdated() throws Exception {
        long j = System.currentTimeMillis();
        String ep = cameraA + "-" + j + "-ep1";
        try (SseTestClient a = SseTestClient.open(port, alice); SseTestClient b = SseTestClient.open(port, bob)) {
            String started = record(cameraA + "-" + j + "-0", 1, 3, j, "{\"episode_id\":\"" + ep + "\"}");
            a.awaitEvent(StreamBroadcaster.EVENT_CREATED, ARRIVES);
            publisher.publishEvent(new com.spatialcam.server.clip.SegmentStored(cameraB, List.of(ep)));
            publisher.publishEvent(new com.spatialcam.server.clip.SegmentStored(cameraA, List.of(ep)));

            assertThat(a.awaitEvent(StreamBroadcaster.EVENT_UPDATED, ARRIVES)).contains("\"eventId\":\"" + started + "\"");
            assertThat(b.awaitEvent(StreamBroadcaster.EVENT_UPDATED, SILENCE)).isNull();
        }
    }

    private String record(String id, int type, int track, long judgedMs, String payload) {
        return record(cameraA, id, type, track, judgedMs, payload);
    }

    private String record(String camera, String id, int type, int track, long judgedMs, String payload) {
        tx.executeWithoutResult(s -> {
            assertThat(events.saveIfAbsent(new com.spatialcam.server.event.EventRecord(id, camera, type, track, 0, null,
                    null, null, null, null, false, payload, java.time.Instant.ofEpochMilli(judgedMs - 1000), new byte[] {1},
                    List.of(), List.of(), judgedMs))).isTrue();
            publisher.publishEvent(new com.spatialcam.server.event.EventRecorded(id, camera, type));
        });
        return id;
    }

    // ------------------------------------------------ 늦게 온 STARTED 클립 → 같은 체류 카드의 포스터 (StayFrameStored, 12-05)

    /** 묶음 지연(3 s)을 넘겨 기다려야 "안 온다" 를 말할 수 있다. */
    static final Duration AFTER_COALESCE = Duration.ofMillis(StreamBroadcaster.SEGMENT_COALESCE_MS + 1500);

    private static String stay(String ep, String phase) {
        return "{\"episode_id\":\"" + ep + "\"" + (phase == null ? "" : ",\"phase\":\"" + phase + "\"") + "}";
    }

    /**
     * STARTED 클립(대표 프레임)이 ENDED 뒤에 도착 → ENDED 카드에 event.updated(포스터가 생겼다). 재전송이 몰려도 묶음 하나에 한 번.
     * 다른 계정(bob)의 카메라가 같은 episode_id 문자열을 써도 그쪽으로는 가지 않는다.
     */
    @Test
    void aLateStartedFrameSignalsTheEndedCardOnceAndOnlyOnThatCamera() throws Exception {
        long j = System.currentTimeMillis();
        String ep = "ep-late-" + UUID.randomUUID();
        try (SseTestClient a = SseTestClient.open(port, alice); SseTestClient b = SseTestClient.open(port, bob)) {
            String started = record(cameraA, cameraA + "-" + j + "-0", 1, 3, j, stay(ep, "LOITERING_PHASE_STARTED"));
            String ended = record(cameraA, cameraA + "-" + j + "-1", 1, 3, j + 20_000, stay(ep, "LOITERING_PHASE_ENDED"));
            String bobs = record(cameraB, cameraB + "-" + j + "-0", 1, 4, j, stay(ep, "LOITERING_PHASE_ENDED"));
            a.awaitEvent(StreamBroadcaster.EVENT_CREATED, ARRIVES);
            a.awaitEvent(StreamBroadcaster.EVENT_CREATED, ARRIVES);
            b.awaitEvent(StreamBroadcaster.EVENT_CREATED, ARRIVES);

            for (int i = 0; i < 5; i++) {   // 같은 클립 재전송 폭주
                publisher.publishEvent(new com.spatialcam.server.clip.StayFrameStored(started, cameraA));
            }

            String[] first = a.nextEvent(ARRIVES);
            assertThat(first).isNotNull();
            assertThat(first[0]).isEqualTo(StreamBroadcaster.EVENT_UPDATED);
            assertThat(first[1]).contains("\"eventId\":\"" + ended + "\"").doesNotContain(started);
            assertThat(a.nextEvent(AFTER_COALESCE)).as("one signal for the burst").isNull();
            assertThat(b.awaitEvent(StreamBroadcaster.EVENT_UPDATED, SILENCE)).as("bob's %s", bobs).isNull();
        }
    }

    /** 체류가 아닌 이벤트의 클립, 또는 이벤트의 카메라와 다른 카메라 이름으로 온 신호 → 추가 신호 없음. */
    @Test
    void framesOfNonStaysOrForeignCamerasSignalNothingMore() throws Exception {
        long j = System.currentTimeMillis();
        String ep = "ep-none-" + UUID.randomUUID();
        try (SseTestClient a = SseTestClient.open(port, alice); SseTestClient b = SseTestClient.open(port, bob)) {
            String fall = record(cameraA, cameraA + "-" + j + "-0", 2, 3, j, null);
            String started = record(cameraA, cameraA + "-" + j + "-1", 1, 4, j, stay(ep, null));
            record(cameraA, cameraA + "-" + j + "-2", 1, 4, j + 10_000, stay(ep, "LOITERING_PHASE_ENDED"));
            record(cameraB, cameraB + "-" + j + "-0", 1, 5, j, stay(ep, null));
            for (int i = 0; i < 3; i++) {
                a.awaitEvent(StreamBroadcaster.EVENT_CREATED, ARRIVES);
            }
            b.awaitEvent(StreamBroadcaster.EVENT_CREATED, ARRIVES);

            publisher.publishEvent(new com.spatialcam.server.clip.StayFrameStored(fall, cameraA));
            publisher.publishEvent(new com.spatialcam.server.clip.StayFrameStored(started, cameraB));   // 행의 카메라 ≠ 신호의 카메라

            assertThat(a.nextEvent(AFTER_COALESCE)).isNull();
            assertThat(b.nextEvent(SILENCE)).isNull();
        }
    }

    // ------------------------------------------------ 체류 이벤트 행 도착 → 같은 체류의 다른 카드 (StayEventRecorded, 검토 S1)

    /** 엣지 수신 경로 그대로 체류 이벤트를 보낸다. */
    private String sendStay(String camera, String id, com.spatialcam.edge.event.v1.LoiteringPhase phase, String ep,
                            long wallMs, long startMs) {
        com.spatialcam.edge.event.v1.LoiteringData.Builder l = com.spatialcam.edge.event.v1.LoiteringData.newBuilder()
                .setPhase(phase).setEpisodeId(ep).setDwellSec((wallMs - startMs) / 1000f);
        l.setEpisodeStartWallMs(startMs);
        DeviceTestCredentials.runAs(camera, () -> grpc.sendMetadata(EventDTO.newBuilder().setEventId(id).setCameraId(camera)
                .setType(EventType.EVENT_TYPE_LOITERING).setWallTimeUnixMs(wallMs).setLoitering(l).build(),
                new NoopObserver()));
        return id;
    }

    /**
     * STARTED 행이 (클립·ENDED 보다) 늦게 도착 → ENDED 카드에 event.updated(이미 와 있던 STARTED 클립의 포스터를 받게). STARTED 자신은
     * event.created 만. 같은 episode_id 를 쓰는 bob 의 카메라로는 가지 않는다.
     */
    @Test
    void aLateStartedRowRefreshesTheEndedCardOnlyOnThatCamera() throws Exception {
        long j = System.currentTimeMillis();
        String ep = "ep-row-" + UUID.randomUUID();
        try (SseTestClient a = SseTestClient.open(port, alice); SseTestClient b = SseTestClient.open(port, bob)) {
            String ended = record(cameraA, cameraA + "-" + j + "-1", 1, 3, j, stay(ep, "LOITERING_PHASE_ENDED"));
            record(cameraB, cameraB + "-" + j + "-0", 1, 4, j, stay(ep, "LOITERING_PHASE_ENDED"));
            a.awaitEvent(StreamBroadcaster.EVENT_CREATED, ARRIVES);
            b.awaitEvent(StreamBroadcaster.EVENT_CREATED, ARRIVES);

            String started = sendStay(cameraA, cameraA + "-" + j + "-0",
                    com.spatialcam.edge.event.v1.LoiteringPhase.LOITERING_PHASE_STARTED, ep, j - 20_000, j - 20_500);

            String[] created = a.nextEvent(ARRIVES);
            assertThat(created).isNotNull();
            assertThat(created[0]).isEqualTo(StreamBroadcaster.EVENT_CREATED);
            assertThat(created[1]).contains(started);
            String[] updated = a.nextEvent(ARRIVES);
            assertThat(updated).isNotNull();
            assertThat(updated[0]).isEqualTo(StreamBroadcaster.EVENT_UPDATED);
            assertThat(updated[1]).contains("\"eventId\":\"" + ended + "\"").doesNotContain(started);
            assertThat(a.nextEvent(AFTER_COALESCE)).isNull();
            assertThat(b.nextEvent(SILENCE)).isNull();
        }
    }

    /** ENDED 행 도착 → STARTED 카드에 event.updated, 그 응답의 recording 은 live 에서 끝남(outSec 있음)으로 바뀌어 있다. */
    @Test
    @SuppressWarnings("unchecked")
    void anEndedRowRefreshesTheStartedCardIntoAFinishedRecording() throws Exception {
        long now = System.currentTimeMillis();
        String ep = "ep-end-" + UUID.randomUUID();
        String run = cameraA + "-" + now + "-r1";
        jdbc.sql("""
                        insert into recording_segments (camera_id, run_id, segment_index, start_wall_ms, end_wall_ms,
                                                        segment_end, content_type, total_bytes, object_key)
                        values (?, ?, 0, ?, ?, 1, 'video/mp2t', 1000, ?)
                        """).params(cameraA, run, now - 30_000, now - 2_000, "segments/" + cameraA + "/" + run + "/0.ts").update();
        jdbc.sql("insert into segment_episodes (camera_id, episode_id, run_id, segment_index) values (?, ?, ?, 0)")
                .params(cameraA, ep, run).update();
        try (SseTestClient a = SseTestClient.open(port, alice)) {
            String started = sendStay(cameraA, cameraA + "-" + now + "-0",
                    com.spatialcam.edge.event.v1.LoiteringPhase.LOITERING_PHASE_STARTED, ep, now - 25_000, now - 25_500);
            assertThat(a.awaitEvent(StreamBroadcaster.EVENT_CREATED, ARRIVES)).contains(started);
            assertThat(a.nextEvent(AFTER_COALESCE)).as("no sibling yet").isNull();
            Map<String, Object> before = (Map<String, Object>) one(started).get("recording");
            assertThat(before).containsEntry("live", true).containsEntry("outSec", null);

            String ended = sendStay(cameraA, cameraA + "-" + now + "-1",
                    com.spatialcam.edge.event.v1.LoiteringPhase.LOITERING_PHASE_ENDED, ep, now - 10_000, now - 25_500);

            assertThat(a.awaitEvent(StreamBroadcaster.EVENT_CREATED, ARRIVES)).contains(ended);
            String[] updated = a.nextEvent(ARRIVES);
            assertThat(updated).isNotNull();
            assertThat(updated[0]).isEqualTo(StreamBroadcaster.EVENT_UPDATED);
            assertThat(updated[1]).contains("\"eventId\":\"" + started + "\"");
            Map<String, Object> after = (Map<String, Object>) one(started).get("recording");
            assertThat(after).containsEntry("live", false);
            assertThat(((Number) after.get("outSec")).doubleValue()).isPositive();
        }
    }

    /**
     * 같은 3 s 창에 STARTED·ENDED 가 연달아 도착(backlog 재전송) → 먼저 온 STARTED 카드는 event.created 때 받은 live 응답이 낡았다 —
     * event.updated 를 받고, 다시 받은 응답은 끝난 recording(검토 S1 [중요]).
     */
    @Test
    @SuppressWarnings("unchecked")
    void stayRowsArrivingInOneWindowStillRefreshTheEarlierCard() throws Exception {
        long now = System.currentTimeMillis();
        String ep = "ep-win-" + UUID.randomUUID();
        String run = cameraA + "-" + now + "-r1";
        jdbc.sql("""
                        insert into recording_segments (camera_id, run_id, segment_index, start_wall_ms, end_wall_ms,
                                                        segment_end, content_type, total_bytes, object_key)
                        values (?, ?, 0, ?, ?, 1, 'video/mp2t', 1000, ?)
                        """).params(cameraA, run, now - 30_000, now - 2_000, "segments/" + cameraA + "/" + run + "/0.ts").update();
        jdbc.sql("insert into segment_episodes (camera_id, episode_id, run_id, segment_index) values (?, ?, ?, 0)")
                .params(cameraA, ep, run).update();
        try (SseTestClient a = SseTestClient.open(port, alice)) {
            String started = sendStay(cameraA, cameraA + "-" + now + "-0",
                    com.spatialcam.edge.event.v1.LoiteringPhase.LOITERING_PHASE_STARTED, ep, now - 25_000, now - 25_500);
            assertThat(a.awaitEvent(StreamBroadcaster.EVENT_CREATED, ARRIVES)).contains(started);
            assertThat((Map<String, Object>) one(started).get("recording")).containsEntry("live", true);   // 화면이 본 낡은 값
            String ended = sendStay(cameraA, cameraA + "-" + now + "-1",
                    com.spatialcam.edge.event.v1.LoiteringPhase.LOITERING_PHASE_ENDED, ep, now - 10_000, now - 25_500);
            assertThat(a.awaitEvent(StreamBroadcaster.EVENT_CREATED, ARRIVES)).contains(ended);

            String[] updated = a.nextEvent(ARRIVES);
            assertThat(updated).as("STARTED refreshed").isNotNull();
            assertThat(updated[0]).isEqualTo(StreamBroadcaster.EVENT_UPDATED);
            assertThat(updated[1]).contains("\"eventId\":\"" + started + "\"");
            assertThat((Map<String, Object>) one(started).get("recording")).containsEntry("live", false);
        }
    }

    /** 역방향: ENDED 가 먼저, 같은 창 안에 늦은 STARTED → ENDED 카드가 event.updated(포스터를 받게). */
    @Test
    void anEndedThenLateStartedInOneWindowRefreshesTheEndedCard() throws Exception {
        long j = System.currentTimeMillis();
        String ep = "ep-rev-" + UUID.randomUUID();
        try (SseTestClient a = SseTestClient.open(port, alice)) {
            String ended = sendStay(cameraA, cameraA + "-" + j + "-1",
                    com.spatialcam.edge.event.v1.LoiteringPhase.LOITERING_PHASE_ENDED, ep, j, j - 20_500);
            assertThat(a.awaitEvent(StreamBroadcaster.EVENT_CREATED, ARRIVES)).contains(ended);
            String started = sendStay(cameraA, cameraA + "-" + j + "-0",
                    com.spatialcam.edge.event.v1.LoiteringPhase.LOITERING_PHASE_STARTED, ep, j - 20_000, j - 20_500);
            assertThat(a.awaitEvent(StreamBroadcaster.EVENT_CREATED, ARRIVES)).contains(started);

            java.util.List<String> updated = new java.util.ArrayList<>();
            for (String[] ev; (ev = a.nextEvent(AFTER_COALESCE)) != null; ) {
                if (StreamBroadcaster.EVENT_UPDATED.equals(ev[0])) {
                    updated.add(ev[1]);
                }
            }
            assertThat(updated).anySatisfy(d -> assertThat(d).contains("\"eventId\":\"" + ended + "\""));
            assertThat(updated).as("at most both cards once").hasSizeLessThanOrEqualTo(2);
        }
    }

    /** 체류가 아닌 이벤트·episode 없는 체류 → event.created 만, 추가 신호 없음. 롤백된 발행 → 신호 없음. */
    @Test
    void nonStaysAndRolledBackStayRowsSignalNothingMore() throws Exception {
        long j = System.currentTimeMillis();
        String ep = "ep-quiet-" + UUID.randomUUID();
        try (SseTestClient a = SseTestClient.open(port, alice)) {
            String sibling = record(cameraA, cameraA + "-" + j + "-9", 1, 3, j, stay(ep, null));
            a.awaitEvent(StreamBroadcaster.EVENT_CREATED, ARRIVES);

            seedFall(cameraA);
            DeviceTestCredentials.runAs(cameraA, () -> grpc.sendMetadata(EventDTO.newBuilder().setEventId(cameraA + "-" + j + "-8")
                    .setCameraId(cameraA).setType(EventType.EVENT_TYPE_LOITERING).setWallTimeUnixMs(j).build(), new NoopObserver()));
            tx.executeWithoutResult(status -> {
                publisher.publishEvent(new com.spatialcam.server.event.StayEventRecorded(cameraA + "-" + j + "-7", cameraA, ep));
                status.setRollbackOnly();
            });

            assertThat(a.awaitEvent(StreamBroadcaster.EVENT_CREATED, ARRIVES)).isNotNull();
            assertThat(a.awaitEvent(StreamBroadcaster.EVENT_CREATED, ARRIVES)).isNotNull();
            assertThat(a.nextEvent(AFTER_COALESCE)).as("nothing for %s", sibling).isNull();
            // FALL·episode 없는 체류는 발행 자체가 없다(롤백분은 직접 발행한 것)
            assertThat(staySignals.seen).noneMatch(e -> e.cameraId().equals(cameraA) && !e.episodeId().equals(ep));
        }
    }

    /** 형식을 벗어난 episode_id(개행·상한 초과) → 이벤트는 저장·ack, 체류 신호만 건너뜀(검토 S2). */
    @Test
    void anEpisodeIdOutsideTheWireFormatSkipsOnlyTheStaySignal() throws Exception {
        long j = System.currentTimeMillis();
        String withNewline = cameraA + "-" + j + "-0";
        String tooLong = cameraA + "-" + j + "-1";
        String fine = cameraA + "-" + j + "-2";
        sendStay(cameraA, withNewline, com.spatialcam.edge.event.v1.LoiteringPhase.LOITERING_PHASE_STARTED, "ep\nx", j, j - 500);
        sendStay(cameraA, tooLong, com.spatialcam.edge.event.v1.LoiteringPhase.LOITERING_PHASE_STARTED, "e".repeat(129), j, j - 500);
        sendStay(cameraA, fine, com.spatialcam.edge.event.v1.LoiteringPhase.LOITERING_PHASE_STARTED, "ep-ok-" + j, j, j - 500);

        assertThat(jdbc.sql("select count(*) from events where event_id in (?, ?, ?)").params(withNewline, tooLong, fine)
                .query(Integer.class).single()).isEqualTo(3);
        assertThat(staySignals.seen).extracting(com.spatialcam.server.event.StayEventRecorded::eventId)
                .contains(fine).doesNotContain(withNewline, tooLong);
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> one(String eventId) {
        ResponseEntity<Map> res = http.get().uri("/api/events/" + eventId)
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + alice).retrieve().toEntity(Map.class);
        assertThat(res.getStatusCode().value()).as("event %s", res.getBody()).isEqualTo(200);
        return res.getBody();
    }

    /** 트랜잭션 안에서 발행되고 커밋 → 커밋 뒤에 신호(AFTER_COMMIT 의 양성 쪽). */
    @Test
    void aCommittedFrameSignalsAfterCommit() throws Exception {
        long j = System.currentTimeMillis();
        String ep = "ep-tx-" + UUID.randomUUID();
        try (SseTestClient a = SseTestClient.open(port, alice)) {
            String started = record(cameraA, cameraA + "-" + j + "-0", 1, 3, j, stay(ep, null));
            String ended = record(cameraA, cameraA + "-" + j + "-1", 1, 3, j + 20_000, stay(ep, "LOITERING_PHASE_ENDED"));
            a.awaitEvent(StreamBroadcaster.EVENT_CREATED, ARRIVES);
            a.awaitEvent(StreamBroadcaster.EVENT_CREATED, ARRIVES);

            tx.executeWithoutResult(status ->
                    publisher.publishEvent(new com.spatialcam.server.clip.StayFrameStored(started, cameraA)));

            assertThat(a.awaitEvent(StreamBroadcaster.EVENT_UPDATED, ARRIVES)).contains("\"eventId\":\"" + ended + "\"");
        }
    }

    /** 트랜잭션 안에서 발행됐는데 롤백 → 신호 없음(롤백된 클립으로 포스터 신호를 보내지 않는다). */
    @Test
    void aRolledBackFrameSignalsNothing() throws Exception {
        long j = System.currentTimeMillis();
        String ep = "ep-rb-" + UUID.randomUUID();
        try (SseTestClient a = SseTestClient.open(port, alice)) {
            String started = record(cameraA, cameraA + "-" + j + "-0", 1, 3, j, stay(ep, null));
            record(cameraA, cameraA + "-" + j + "-1", 1, 3, j + 20_000, stay(ep, "LOITERING_PHASE_ENDED"));
            a.awaitEvent(StreamBroadcaster.EVENT_CREATED, ARRIVES);
            a.awaitEvent(StreamBroadcaster.EVENT_CREATED, ARRIVES);

            tx.executeWithoutResult(status -> {
                publisher.publishEvent(new com.spatialcam.server.clip.StayFrameStored(started, cameraA));
                status.setRollbackOnly();
            });

            assertThat(a.nextEvent(AFTER_COALESCE)).isNull();
        }
    }

    @Test
    void clipArrivalSignalsEventUpdated() throws Exception {
        // 실제 클립 저장 경로(ClipIngest → 스토리지 → clips)는 ClipUploadTests 가 검증한다 — 여기서는 신호 전달만
        try (SseTestClient a = SseTestClient.open(port, alice)) {
            String eventId = "test-" + UUID.randomUUID();
            publisher.publishEvent(new ClipStored(eventId, cameraA));

            assertThat(a.awaitEvent(StreamBroadcaster.EVENT_UPDATED, ARRIVES))
                    .contains("\"eventId\":\"" + eventId + "\"");
        }
    }

    @Test
    void descriptionEditSignalsEventUpdatedToTheOwnerOnly() throws Exception {
        try (SseTestClient a = SseTestClient.open(port, alice); SseTestClient b = SseTestClient.open(port, bob)) {
            String eventId = seedFall(cameraA);
            a.awaitEvent(StreamBroadcaster.EVENT_CREATED, ARRIVES);   // 앞선 신호는 비워 둔다

            ResponseEntity<Map> edited = patch(alice, "/api/events/" + eventId + "/tag", Map.of("text", "엄마가 소파 앞에서 넘어졌다"));
            assertThat(edited.getStatusCode().value()).isEqualTo(200);

            // 다른 기기의 피드도 새 문장을 받게 — 클립 도착과 같은 신호, 식별자만(문장·이름 없음)
            assertThat(a.awaitEvent(StreamBroadcaster.EVENT_UPDATED, ARRIVES))
                    .contains("\"eventId\":\"" + eventId + "\"").contains("\"cameraId\":\"" + cameraA + "\"")
                    .doesNotContain("엄마").doesNotContain("소파");
            assertThat(b.awaitEvent(StreamBroadcaster.EVENT_UPDATED, SILENCE)).isNull();

            // 다시 고쳐도 같은 신호. 거절된 요청(text null — 되돌리기 없음)은 신호가 없다
            ResponseEntity<Map> rejected = patch(alice, "/api/events/" + eventId + "/tag", Collections.singletonMap("text", null));
            assertThat(rejected.getStatusCode().value()).isEqualTo(400);
            assertThat(a.awaitEvent(StreamBroadcaster.EVENT_UPDATED, SILENCE)).isNull();
            ResponseEntity<Map> replaced = patch(alice, "/api/events/" + eventId + "/tag", Map.of("text", "엄마가 현관에서 넘어졌다"));
            assertThat(replaced.getStatusCode().value()).isEqualTo(200);
            assertThat(a.awaitEvent(StreamBroadcaster.EVENT_UPDATED, ARRIVES)).contains("\"eventId\":\"" + eventId + "\"");
        }
    }

    @Test
    void rolledBackDescriptionEditSendsNothing() throws Exception {
        long aliceId = jdbc.sql("select id from users where username = ?").param(aliceName).query(Long.class).single();
        try (SseTestClient a = SseTestClient.open(port, alice)) {
            String eventId = seedFall(cameraA);
            a.awaitEvent(StreamBroadcaster.EVENT_CREATED, ARRIVES);

            tx.executeWithoutResult(status -> {
                tags.setTag(aliceId, eventId, "롤백될 설명");
                status.setRollbackOnly();
            });

            assertThat(a.awaitEvent(StreamBroadcaster.EVENT_UPDATED, SILENCE)).isNull();
            assertThat(jdbc.sql("select count(*) from event_tag_overrides where event_id = ?").param(eventId)
                    .query(Integer.class).single()).isZero();
            // 장부 쓰기도 같은 트랜잭션이라 함께 롤백 — 세대가 오르지 않았다
            assertThat(jdbc.sql("select coalesce(max(text_generation), 0) from event_index where event_id = ?").param(eventId)
                    .query(Long.class).single()).isZero();
        }
    }

    /** S-3: 프로필 삭제가 되돌린 설명마다 event.updated(식별자만) — 다른 기기의 피드가 자동 문장으로 바뀌게. */
    @Test
    void deletingAProfileSignalsEventUpdatedForRevertedDescriptions() throws Exception {
        try (SseTestClient a = SseTestClient.open(port, alice)) {
            String profileId = registerMom(a);
            String eventId = seedFall(cameraA);
            a.awaitEvent(StreamBroadcaster.EVENT_CREATED, ARRIVES);
            assertThat(patch(alice, "/api/events/" + eventId + "/tag", Map.of("text", "엄마가 소파 앞에서 넘어졌다"))
                    .getStatusCode().value()).isEqualTo(200);
            a.awaitEvent(StreamBroadcaster.EVENT_UPDATED, ARRIVES);

            assertThat(http.delete().uri("/api/profiles/" + profileId).header(HttpHeaders.AUTHORIZATION, "Bearer " + alice)
                    .retrieve().toBodilessEntity().getStatusCode().value()).isEqualTo(204);

            assertThat(a.awaitEvent(StreamBroadcaster.EVENT_UPDATED, ARRIVES))
                    .contains("\"eventId\":\"" + eventId + "\"").doesNotContain("엄마");
        }
    }

    /** 프로필 삭제가 롤백되면 설명 되돌리기도 롤백 — 수정본·세대 그대로, 신호 없음. */
    @Test
    void rolledBackProfileDeletionKeepsTheDescriptions() throws Exception {
        long aliceId = jdbc.sql("select id from users where username = ?").param(aliceName).query(Long.class).single();
        try (SseTestClient a = SseTestClient.open(port, alice)) {
            String profileId = registerMom(a);
            String eventId = seedFall(cameraA);
            a.awaitEvent(StreamBroadcaster.EVENT_CREATED, ARRIVES);
            tags.setTag(aliceId, eventId, "엄마가 넘어졌다");
            a.awaitEvent(StreamBroadcaster.EVENT_UPDATED, ARRIVES);

            tx.executeWithoutResult(status -> {
                profiles.delete(aliceId, profileId);
                status.setRollbackOnly();
            });

            assertThat(a.awaitEvent(StreamBroadcaster.EVENT_UPDATED, SILENCE)).isNull();
            assertThat(jdbc.sql("select text from event_tag_overrides where event_id = ?").param(eventId)
                    .query(String.class).single()).isEqualTo("엄마가 넘어졌다");
            assertThat(jdbc.sql("select text_generation from event_index where event_id = ?").param(eventId)
                    .query(Long.class).single()).isEqualTo(1L);
            assertThat(jdbc.sql("select deleted from profiles where profile_id = ?").param(profileId)
                    .query(Boolean.class).single()).isFalse();
        }
    }

    /** B2: 같은 이름으로 바꾸면 version 이 그대로이므로 profile.changed 도 없다(엣지·다른 기기가 다시 조회하지 않게). */
    @Test
    void renamingToTheSameNameSendsNoProfileChange() throws Exception {
        try (SseTestClient a = SseTestClient.open(port, alice)) {
            String profileId = registerMom(a);

            assertThat(patch(alice, "/api/profiles/" + profileId, Map.of("name", " 엄마 ")).getStatusCode().value())
                    .isEqualTo(200);
            assertThat(a.awaitEvent(StreamBroadcaster.PROFILE_CHANGED, SILENCE)).isNull();

            assertThat(patch(alice, "/api/profiles/" + profileId, Map.of("name", "어머니")).getStatusCode().value())
                    .isEqualTo(200);
            assertThat(a.awaitEvent(StreamBroadcaster.PROFILE_CHANGED, ARRIVES)).contains("\"kind\":\"renamed\"");
        }
    }

    /** cameraA 에 "엄마" 프로필을 등록하고 그 신호까지 비운다. */
    private String registerMom(SseTestClient a) throws InterruptedException {
        String unknown = seedViaIngest(cameraA);
        a.awaitEvent(StreamBroadcaster.UNKNOWN_CREATED, ARRIVES);
        ResponseEntity<Map> created = post(alice, "/api/profiles", Map.of("name", "엄마", "unknownEventIds", List.of(unknown)));
        assertThat(created.getStatusCode().value()).isEqualTo(201);
        a.awaitEvent(StreamBroadcaster.PROFILE_CHANGED, ARRIVES);
        return (String) created.getBody().get("profileId");
    }

    @Test
    void passwordChangeClosesThatUsersStreamsOnly() throws Exception {
        // 토큰은 연결을 열 때만 검사한다 — 비밀번호가 바뀌면 열린 연결을 닫아야 무효 토큰으로 연 연결이 신호를 계속 받지 않는다
        try (SseTestClient mine = SseTestClient.open(port, alice);
             SseTestClient other = SseTestClient.open(port, bob)) {
            assertThat(mine.awaitComment("connected", ARRIVES)).isTrue();
            assertThat(other.awaitComment("connected", ARRIVES)).isTrue();

            ResponseEntity<Map> changed = post(alice, "/api/auth/password",
                    Map.of("currentPassword", PASSWORD, "newPassword", "bright-hill-evening"));
            assertThat(changed.getStatusCode().value()).isEqualTo(200);

            assertThat(mine.awaitEnd(ARRIVES)).isTrue();          // 정상 종료 → 브라우저는 retry 뒤 새 쿠키로 다시 붙는다
            assertThat(other.awaitEnd(SILENCE)).isFalse();        // 다른 사용자는 그대로
            try (SseTestClient renewed = SseTestClient.open(port, (String) changed.getBody().get("access_token"));
                 SseTestClient stale = SseTestClient.open(port, alice)) {
                assertThat(renewed.status).isEqualTo(200);        // 새 토큰으로 다시 연결
                assertThat(stale.status).isEqualTo(401);          // 옛 토큰은 다시 붙지 못한다
            }
        }
    }

    @Test
    void heartbeatKeepsTheConnectionAlive() throws Exception {
        try (SseTestClient a = SseTestClient.open(port, alice)) {
            assertThat(a.awaitComment("ping", ARRIVES)).isTrue();
        }
    }

    // ---------------------------------------------------------------- helpers

    /** ack 를 버리는 응답 관찰자 — 이 테스트는 SSE 신호만 본다. */
    private static final class NoopObserver implements StreamObserver<Ack> {
        @Override public void onNext(Ack value) { }
        @Override public void onError(Throwable t) { throw new AssertionError(t); }
        @Override public void onCompleted() { }
    }

    /** 엣지가 보낸 Unknown 감지를 수신 경로 그대로 처리시킨다 (gRPC 전송 단계만 건너뜀). */
    private String seedViaIngest(String cameraId) {
        String eventId = "test-" + UUID.randomUUID();
        UnknownData.Builder u = UnknownData.newBuilder().setProfileId("unknown-1").setBestScore(-1f);
        for (int i = 0; i < 512; i++) {
            u.addEmbedding(i == 0 ? 1f : 0f);
        }
        ingest.onEventStored(EventDTO.newBuilder()
                .setEventId(eventId)
                .setCameraId(cameraId)
                .setType(EventType.EVENT_TYPE_UNKNOWN_DETECTED)
                .setProfileId("unknown-1")
                .setWallTimeUnixMs(System.currentTimeMillis())
                .setUnknown(u)
                .build());
        return eventId;
    }

    /** 엣지가 SendMetadata 로 보낸 낙상 이벤트(설명을 고칠 수 있는 종류) — newEventReachesOnlyTheOwner 와 같은 경로. */
    private String seedFall(String cameraId) {
        String eventId = cameraId + "-" + UUID.randomUUID();   // 엣지 형식 — 서버가 접두어를 검사한다
        DeviceTestCredentials.runAs(cameraId, () -> grpc.sendMetadata(EventDTO.newBuilder().setEventId(eventId)
                .setCameraId(cameraId).setType(EventType.EVENT_TYPE_FALL)
                .setWallTimeUnixMs(System.currentTimeMillis()).build(), new NoopObserver()));
        return eventId;
    }

    private ResponseEntity<Map> patch(String token, String uri, Map<String, Object> body) {
        return http.patch().uri(uri).header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                .contentType(MediaType.APPLICATION_JSON).body(body).retrieve().toEntity(Map.class);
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

    private ResponseEntity<Map> post(String token, String uri, Map<String, Object> body) {
        return http.post().uri(uri).header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                .contentType(MediaType.APPLICATION_JSON).body(body).retrieve().toEntity(Map.class);
    }
}
