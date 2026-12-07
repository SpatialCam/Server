package com.spatialcam.server.event;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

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
import com.spatialcam.server.S3TestcontainersConfiguration;
import com.spatialcam.server.TestcontainersConfiguration;
import com.spatialcam.server.clip.ClipRecord;
import com.spatialcam.server.clip.ClipStore;
import com.spatialcam.server.recording.SegmentGc;
import com.spatialcam.server.storage.ObjectStorage;
import com.spatialcam.server.storage.StoragePurger;

/**
 * 이벤트 삭제(DELETE /api/events/{id}) — 실제 Postgres·MinIO. 가장 중요한 것은 <b>다른 이벤트가 쓰는 영상이 지워지지 않는다</b>는
 * 것: 병합 클립(한 영상을 여러 이벤트가 같이 씀)과 연속 녹화 조각(시간대가 겹치는 두 체류)을 각각 증명한다. 그리고 삭제와 겹친
 * 재전송이 남긴 것을 보정 sweep 이 지우고, 기기가 보낸 내용만으로는 살아 있는 이벤트가 지워지지 않는다.
 * purger·보정 sweep 의 주기 실행은 멀리 미루고 테스트가 직접 부른다.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.grpc.server.port=0",
        "spatialcam.auth.admin-password=event-delete-admin",
        "spatialcam.auth.jwt-secret=dGVzdC1qd3Qtc2VjcmV0LTAxMjM0NTY3ODlhYmNkZWY=",
        "spatialcam.storage.purge-initial-delay-ms=3600000",
        "spatialcam.event.delete-sweep-initial-delay-ms=3600000"
})
@Import({TestcontainersConfiguration.class, S3TestcontainersConfiguration.class})
@SuppressWarnings("unchecked")
class EventDeletionTests {

    static final String PASSWORD = "quiet-fold-river";
    static final int LOITERING = EventType.EVENT_TYPE_LOITERING.getNumber();
    static final int TRANSIT = EventType.EVENT_TYPE_TRANSIT.getNumber();
    static final int FALL = EventType.EVENT_TYPE_FALL.getNumber();
    static final int UNKNOWN = EventType.EVENT_TYPE_UNKNOWN_DETECTED.getNumber();
    static final byte[] VIDEO = {0, 0, 0, 24, 'f', 't', 'y', 'p'};
    static final byte[] FRAME = {(byte) 0xFF, (byte) 0xD8, 1, 2};

    @Value("${local.server.port}")
    int port;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    EventStore events;

    @Autowired
    ClipStore clips;

    @Autowired
    ObjectStorage storage;

    @Autowired
    StoragePurger purger;

    @Autowired
    EventDeletionService deletion;

    @Autowired
    SegmentGc gc;

    private RestClient http;
    private String alice;
    private String camera;
    private String process;
    private long t;

    @BeforeEach
    void setUp() {
        http = RestClient.builder().baseUrl("http://localhost:" + port)
                .defaultStatusHandler(HttpStatusCode::isError, (req, res) -> { }).build();
        String name = "u" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        alice = signUp(name);
        camera = "cam-del-" + UUID.randomUUID();
        jdbc.sql("""
                        insert into cameras (camera_id, secret_hash, owner_id, claimed_at)
                        values (:camera, '{noop}unused', (select id from users where username = :user), now())
                        """).param("camera", camera).param("user", name).update();
        t = Instant.now().minusSeconds(600).truncatedTo(ChronoUnit.MILLIS).toEpochMilli();
        process = camera + "-" + t;
    }

    // ───────────────────────── API 계약 ─────────────────────────

    @Test
    void deleteAnswers204ThenTheEventIsGoneAndASecondDeleteIsStill204() {
        String fall = save(process + "-0", FALL, 4, t, null);
        String other = save(process + "-1", FALL, 5, t + 1000, null);

        assertThat(delete(alice, fall)).isEqualTo(204);

        assertThat(status(alice, "/api/events/" + fall)).isEqualTo(404);
        assertThat(status(alice, "/api/events/" + other)).isEqualTo(200);
        assertThat(feedIds()).contains(other).doesNotContain(fall);
        assertThat(delete(alice, fall)).isEqualTo(204);   // 멱등
        // 대상·가구 위치 등은 FK cascade 로 같이 사라진다
        assertThat(count("select count(*) from event_participants where event_id = ?", fall)).isZero();
        assertThat(jdbc.sql("select camera_id || '|' || (deleted_by is not null) || '|' || (vectors_purged_at is null) "
                + "from deleted_events where event_id = ?").param(fall).query(String.class).single())
                .isEqualTo(camera + "|true|true");
        // 재전송은 저장되지 않는다
        assertThat(events.saveIfAbsent(event(fall, FALL, 4, t, null))).isFalse();
        assertThat(status(alice, "/api/events/" + fall)).isEqualTo(404);
    }

    @Test
    void unknownIdsOtherAccountsLongIdsAndDetectionsAreRefused() {
        String fall = save(process + "-0", FALL, 4, t, null);
        String detection = save(process + "-1", UNKNOWN, 5, t, null);
        String mallory = signUp("u" + UUID.randomUUID().toString().replace("-", "").substring(0, 12));

        assertThat(delete(alice, process + "-999")).isEqualTo(404);
        assertThat(delete(mallory, fall)).isEqualTo(404);          // 남의 것 — 없는 것과 같은 답
        assertThat(delete(null, fall)).isEqualTo(401);
        assertThat(delete(alice, "x".repeat(200))).isEqualTo(400);
        assertThat(delete(alice, detection)).isEqualTo(409);       // 감지는 아직 지울 수 없다

        assertThat(status(alice, "/api/events/" + fall)).isEqualTo(200);
        assertThat(count("select count(*) from events where event_id = ?", detection)).isEqualTo(1);
        assertThat(count("select count(*) from deleted_events where camera_id = ?", camera)).isZero();
        // 지운 뒤에도 남의 계정에는 404(지운 기록의 존재를 흘리지 않는다)
        assertThat(delete(alice, fall)).isEqualTo(204);
        assertThat(delete(mallory, fall)).isEqualTo(404);
    }

    /** 체류 카드를 지우면 같은 체류의 시작·종료와 그 카드로 접혀 있던 도착이 함께 지워지고, SSE 가 그 id 전부를 알린다. */
    @Test
    void deletingAStayRemovesItsStartEndAndTheFoldedArrivalAndSignalsAllOfThem() throws Exception {
        String ep = process + "-ep1";
        String settled = save(process + "-0", TRANSIT, 3, t, "{\"end\":\"TRANSIT_END_SETTLED\"}");
        String started = save(process + "-1", LOITERING, 3, t + 1000, stay(ep, "LOITERING_PHASE_STARTED", t));
        String ended = save(process + "-2", LOITERING, 3, t + 30_000, stay(ep, "LOITERING_PHASE_ENDED", t));
        String otherStay = save(process + "-3", LOITERING, 7, t + 2000, stay(process + "-ep2", "LOITERING_PHASE_STARTED", t));
        String fall = save(process + "-4", FALL, 3, t + 5000, null);
        BlockingQueue<String> stream = openStream(alice);

        assertThat(delete(alice, ended)).isEqualTo(204);   // 종료 쪽으로 지워도 체류 전체

        assertThat(feedIds()).contains(otherStay, fall).doesNotContain(settled, started, ended);
        assertThat(count("select count(*) from events where event_id in (?, ?, ?)", settled, started, ended)).isZero();
        assertThat(jdbc.sql("select event_id from deleted_events where camera_id = ? and episode_id = ? order by event_id")
                .params(camera, ep).query(String.class).list()).containsExactly(started, ended);
        String data = awaitSignal(stream, "event.deleted");
        assertThat(data).contains("\"cameraId\":\"" + camera + "\"", "\"eventIds\":[", settled, started, ended)
                .doesNotContain(otherStay, fall);
        // 삭제 뒤에 처음 오는 그 체류의 이벤트(새 id)도 막힌다
        assertThat(events.saveIfAbsent(event(process + "-9", LOITERING, 3, t + 40_000, stay(ep, "LOITERING_PHASE_ENDED", t))))
                .isFalse();
    }

    // ───────────────────────── 같이 쓰는 영상 ─────────────────────────

    /**
     * 체류가 아닌 이벤트 둘이 한 병합 클립을 같이 쓴다(대표 = 쓰러짐, 연결 = 이동). 하나를 지워도 다른 쪽은 계속 재생되고 오브젝트가
     * 남는다. 둘 다 지운 뒤에만 오브젝트가 지워진다. 그 사이의 재전송은 지운 쪽을 되살리지 않는다.
     */
    @Test
    void mergedClipSurvivesUntilEveryEventThatUsesItIsDeleted() {
        String fall = save(process + "-0", FALL, 4, t, null);
        String transit = save(process + "-1", TRANSIT, 4, t + 800, null);
        ClipRecord clip = uploadClip(fall, List.of(transit));
        assertThat(clips.save(clip)).isEqualTo(ClipStore.Saved.FIRST);
        assertThat(clipOf(transit)).isNotNull();

        assertThat(delete(alice, fall)).isEqualTo(204);   // 대표를 먼저 지운다
        purger.purge();

        assertThat(storage.read(clip.objectKey())).as("video still used by the other event").isPresent();
        assertThat(clipOf(transit)).as("the other event still plays").isNotNull();
        assertThat(storage.read(clip.keyframeKey())).as("frame of the deleted event").isEmpty();
        assertThat(jdbc.sql("select keyframe_key is null from clips where event_id = ?").param(fall)
                .query(Boolean.class).single()).isTrue();

        // 엣지가 같은 클립을 다시 보낸다(헤더 그대로): 영상·남은 연결은 유지, 지운 대표의 프레임은 되살아나지 않는다
        uploadClip(fall, List.of(transit));
        assertThat(clips.save(clip)).isEqualTo(ClipStore.Saved.AGAIN);
        purger.purge();
        assertThat(storage.read(clip.objectKey())).isPresent();
        assertThat(storage.read(clip.keyframeKey())).isEmpty();
        assertThat(clipOf(transit)).isNotNull();

        assertThat(delete(alice, transit)).isEqualTo(204);   // 마지막 이벤트
        purger.purge();

        assertThat(storage.read(clip.objectKey())).isEmpty();
        assertThat(count("select count(*) from clips where event_id = ?", fall)).isZero();
        assertThat(count("select count(*) from clip_event_links where clip_event_id = ?", fall)).isZero();
        assertThat(count("select count(*) from storage_deletions where lock_key = ?", ClipStore.lockKey(camera, fall))).isZero();
        // 그 뒤의 재전송은 저장되지 않고, 올라온 오브젝트도 지워진다
        uploadClip(fall, List.of(transit));
        assertThat(clips.save(clip)).isEqualTo(ClipStore.Saved.DELETED);
        purger.purge();
        assertThat(storage.read(clip.objectKey())).isEmpty();
    }

    /** 같은 상황에서 연결 쪽을 먼저 지운다: 대표는 계속 재생되고 프레임도 남는다. 대표까지 지우면 전부 지워진다. */
    @Test
    void deletingTheLinkedEventFirstKeepsTheRepresentativeIntact() {
        String fall = save(process + "-0", FALL, 4, t, null);
        String transit = save(process + "-1", TRANSIT, 4, t + 800, null);
        ClipRecord clip = uploadClip(fall, List.of(transit));
        clips.save(clip);

        assertThat(delete(alice, transit)).isEqualTo(204);
        purger.purge();

        assertThat(clipOf(fall)).isNotNull();
        assertThat(storage.read(clip.objectKey())).isPresent();
        assertThat(storage.read(clip.keyframeKey())).isPresent();
        assertThat(count("select count(*) from clip_event_links where clip_event_id = ?", fall)).isZero();

        assertThat(delete(alice, fall)).isEqualTo(204);
        purger.purge();
        assertThat(storage.read(clip.objectKey())).isEmpty();
        assertThat(storage.read(clip.keyframeKey())).isEmpty();
    }

    /**
     * 클립이 메타보다 먼저 온 경우: 연결된 이벤트의 events 행이 아직 없을 때 대표를 지워도 클립은 남는다(그 이벤트도 영상의 주인이다).
     * 메타가 뒤늦게 오면 그 이벤트에서 재생된다.
     */
    @Test
    void clipIsKeptForALinkedEventWhoseMetadataHasNotArrivedYet() {
        String fall = save(process + "-0", FALL, 4, t, null);
        String late = process + "-1";                       // events 행이 아직 없다
        ClipRecord clip = uploadClip(fall, List.of(late));
        clips.save(clip);

        assertThat(delete(alice, fall)).isEqualTo(204);
        purger.purge();
        deletion.sweep();                                   // 보정도 이 클립을 건드리지 않는다
        purger.purge();

        assertThat(storage.read(clip.objectKey())).isPresent();
        assertThat(count("select count(*) from clips where event_id = ?", fall)).isEqualTo(1);

        save(late, TRANSIT, 4, t + 800, null);              // 메타 도착
        assertThat(clipOf(late)).as("late event plays the shared clip").isNotNull();
    }

    /**
     * 시간대가 겹치는 두 체류가 연속 녹화 조각을 같이 쓴다. 하나를 지워도 다른 체류의 재생 목록은 그대로이고(구멍 없음), 조각 GC 가
     * 돈 뒤에도 같이 쓰던 조각은 남는다. 지운 체류만 쓰던 조각은 GC 가 지운다.
     */
    @Test
    void segmentsSharedWithAnotherStayStayPlayable() {
        String epA = process + "-epA";
        String epB = process + "-epB";
        String a = save(process + "-0", LOITERING, 3, t + 1000, stay(epA, "LOITERING_PHASE_STARTED", t + 5_000));
        save(process + "-1", LOITERING, 3, t + 28_000, stay(epA, "LOITERING_PHASE_ENDED", t + 5_000));
        String b = save(process + "-2", LOITERING, 7, t + 20_000, stay(epB, "LOITERING_PHASE_STARTED", t + 25_000));
        save(process + "-3", LOITERING, 7, t + 38_000, stay(epB, "LOITERING_PHASE_ENDED", t + 25_000));
        String run = process + "-r1";
        segment(run, 0, t, t + 10_000, List.of(epA));
        segment(run, 1, t + 10_000, t + 20_000, List.of(epA));
        segment(run, 2, t + 20_000, t + 30_000, List.of(epA, epB));     // 같이 쓰는 조각
        segment(run, 3, t + 30_000, t + 40_000, List.of(epB));
        String playlistB = "/api/events/" + b + "/hls/index.m3u8";
        String before = body(alice, playlistB);
        assertThat(before).contains("seg/" + run + "/2.ts", "seg/" + run + "/3.ts");
        assertThat(status(alice, "/api/events/" + a + "/hls/index.m3u8")).isEqualTo(200);

        assertThat(delete(alice, a)).isEqualTo(204);

        assertThat(status(alice, "/api/events/" + a + "/hls/index.m3u8")).isEqualTo(404);
        assertThat(body(alice, playlistB)).isEqualTo(before);
        // 조각 GC: 보존 기간이 지난 것으로 만들어 지금 판정하게 한다
        jdbc.sql("update recording_segments set received_at = now() - interval '3 days' where camera_id = ?").param(camera).update();
        gc.sweep();
        purger.purge();

        assertThat(body(alice, playlistB)).as("no hole in the other stay's playlist").isEqualTo(before);
        assertThat(status(alice, "/api/events/" + b + "/hls/seg/" + run + "/2.ts")).isEqualTo(200);
        assertThat(status(alice, "/api/events/" + b + "/hls/seg/" + run + "/3.ts")).isEqualTo(200);
        assertThat(jdbc.sql("select segment_index from recording_segments where camera_id = ? order by 1").param(camera)
                .query(Integer.class).list()).containsExactly(2, 3);
        assertThat(storage.read(segmentKey(run, 0))).isEmpty();
        assertThat(storage.read(segmentKey(run, 2))).isPresent();
    }

    // ───────────────────────── 삭제와 겹친 수신 ─────────────────────────

    /**
     * 삭제 커밋과 겹쳐 들어온 것(저장 문장이 지운 기록을 보지 못한 경우)을 보정 sweep 이 지운다: 같은 id 의 재전송, 지운 체류의 늦은
     * 종료(새 id)와 그 클립, 메타보다 먼저 온 클립. 겹침 자체는 시간에 달려 있어 그 결과(행이 들어가 있는 상태)를 직접 만든다.
     */
    @Test
    void sweepRemovesWhatSlippedInWhileTheDeletionWasCommitting() {
        String ep = process + "-ep1";
        String started = save(process + "-0", LOITERING, 3, t, stay(ep, "LOITERING_PHASE_STARTED", t));
        String fall = save(process + "-1", FALL, 4, t, null);
        String survivor = save(process + "-2", FALL, 5, t, null);
        assertThat(delete(alice, started)).isEqualTo(204);
        assertThat(delete(alice, fall)).isEqualTo(204);
        jdbc.sql("update deleted_events set vectors_purged_at = now() where camera_id = ?").param(camera).update();
        // 겹친 저장이 들어간 모양
        insertRaw(fall, FALL, null);                                                 // 같은 id 의 재전송
        String ended = process + "-7";
        insertRaw(ended, LOITERING, stay(ep, "LOITERING_PHASE_ENDED", t));           // 지운 체류의 늦은 종료(새 id)
        ClipRecord endedClip = uploadClip(ended, List.of());
        assertThat(clips.save(endedClip)).isEqualTo(ClipStore.Saved.FIRST);          // 그 클립(아직 지운 기록이 없어 저장된다)

        assertThat(deletion.sweep()).isEqualTo(2);
        purger.purge();

        assertThat(count("select count(*) from events where camera_id = ?", camera)).isEqualTo(1);
        assertThat(status(alice, "/api/events/" + survivor)).isEqualTo(200);
        assertThat(jdbc.sql("select count(*) from deleted_events where camera_id = ? and event_id in (?, ?) "
                + "and vectors_purged_at is null").params(camera, fall, ended).query(Integer.class).single())
                .as("stored events were indexed — their vectors must be purged again").isEqualTo(2);
        assertThat(count("select count(*) from clips where event_id = ?", ended)).isZero();
        assertThat(storage.read(endedClip.objectKey())).isEmpty();
        assertThat(storage.read(endedClip.keyframeKey())).isEmpty();
        assertThat(deletion.sweep()).isZero();   // 수렴
    }

    /**
     * 지운 체류의 늦은 종료의 클립이 메타보다 먼저 온 경우: 클립은 저장되고(아직 지운 기록이 없다), 이어 온 메타는 막히면서 그 id 가
     * 지운 것으로 기록된다. 남은 클립 행·오브젝트는 보정 sweep 이 지운다.
     */
    @Test
    void sweepRemovesTheClipThatArrivedBeforeTheBlockedEventOfADeletedStay() {
        String ep = process + "-ep1";
        String started = save(process + "-0", LOITERING, 3, t, stay(ep, "LOITERING_PHASE_STARTED", t));
        assertThat(delete(alice, started)).isEqualTo(204);
        String ended = process + "-7";
        ClipRecord clip = uploadClip(ended, List.of());
        assertThat(clips.save(clip)).isEqualTo(ClipStore.Saved.FIRST);
        EventRecord meta = event(ended, LOITERING, 3, t + 30_000, stay(ep, "LOITERING_PHASE_ENDED", t));
        assertThat(events.saveIfAbsent(meta)).isFalse();
        events.rememberDeleted(meta);                      // gRPC 수신이 하는 일

        deletion.sweep();
        purger.purge();

        assertThat(count("select count(*) from clips where event_id = ?", ended)).isZero();
        assertThat(storage.read(clip.objectKey())).isEmpty();
    }

    /**
     * 기기가 살아 있는 이벤트를 지우게 만들 수 없다: 자기 카메라의 살아 있는 이벤트 id 를 "지운 체류의 이벤트" 모양으로 다시 보내도
     * 그 이벤트와 클립은 그대로다(지운 기록이 생기지 않으므로 보정 sweep 도 건드리지 않는다).
     */
    @Test
    void aDeviceCannotMakeTheServerDeleteALiveEvent() {
        String ep = process + "-ep1";
        String started = save(process + "-0", LOITERING, 3, t, stay(ep, "LOITERING_PHASE_STARTED", t));
        String live = save(process + "-1", FALL, 4, t, null);
        ClipRecord clip = uploadClip(live, List.of());
        clips.save(clip);
        assertThat(delete(alice, started)).isEqualTo(204);

        EventRecord forged = event(live, LOITERING, 3, t, stay(ep, "LOITERING_PHASE_ENDED", t));
        assertThat(events.saveIfAbsent(forged)).isFalse();
        assertThat(events.deleted(forged)).isTrue();
        events.rememberDeleted(forged);
        assertThat(deletion.sweep()).isZero();
        purger.purge();

        assertThat(status(alice, "/api/events/" + live)).isEqualTo(200);
        assertThat(clipOf(live)).isNotNull();
        assertThat(storage.read(clip.objectKey())).isPresent();
        assertThat(count("select count(*) from deleted_events where event_id = ?", live)).isZero();
    }

    // ───────────────────────── helpers ─────────────────────────

    private String signUp(String name) {
        assertThat(http.post().uri("/api/auth/signup").contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("username", name, "password", PASSWORD, "privacyConsent", true))
                .retrieve().toBodilessEntity().getStatusCode().value()).isEqualTo(201);
        return (String) http.post().uri("/api/auth/login").contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("username", name, "password", PASSWORD)).retrieve().toEntity(Map.class).getBody()
                .get("access_token");
    }

    private int delete(String token, String eventId) {
        var req = http.delete().uri(URI.create("http://localhost:" + port + "/api/events/" + eventId));
        if (token != null) {
            req = req.header(HttpHeaders.AUTHORIZATION, "Bearer " + token);
        }
        return req.retrieve().toBodilessEntity().getStatusCode().value();
    }

    private int status(String token, String path) {
        return http.get().uri(URI.create("http://localhost:" + port + path))
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + token).retrieve().toEntity(byte[].class).getStatusCode().value();
    }

    private String body(String token, String path) {
        ResponseEntity<String> res = http.get().uri(URI.create("http://localhost:" + port + path))
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + token).retrieve().toEntity(String.class);
        assertThat(res.getStatusCode().value()).as(path).isEqualTo(200);
        return res.getBody();
    }

    private List<Object> feedIds() {
        List<Map<String, Object>> feed = http.get().uri("/api/events").header(HttpHeaders.AUTHORIZATION, "Bearer " + alice)
                .retrieve().toEntity(List.class).getBody();
        return feed.stream().map(e -> e.get("eventId")).toList();
    }

    /** 그 이벤트의 재생 정보(없으면 null) — 화면이 재생 버튼을 그리는 근거. */
    private Object clipOf(String eventId) {
        ResponseEntity<Map> res = http.get().uri("/api/events/" + eventId)
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + alice).retrieve().toEntity(Map.class);
        assertThat(res.getStatusCode().value()).as("event %s", eventId).isEqualTo(200);
        return res.getBody().get("clip");
    }

    private String save(String id, int type, int track, long atMs, String payload) {
        assertThat(events.saveIfAbsent(event(id, type, track, atMs, payload))).isTrue();
        return id;
    }

    private EventRecord event(String id, int type, int track, long atMs, String payload) {
        return new EventRecord(id, camera, type, track, 0, null, null, null, null, null, false, payload,
                Instant.ofEpochMilli(atMs), new byte[] {1}, List.of(), List.of(), atMs);
    }

    /** 저장 문장의 "지운 것이면 건너뜀" 을 거치지 않고 넣는다 — 삭제 커밋과 겹쳐 들어간 행의 모양. */
    private void insertRaw(String id, int type, String payload) {
        jdbc.sql("""
                        insert into events (event_id, camera_id, type, track_id, class_id, payload, wall_time, raw)
                        values (?, ?, ?, 3, 0, cast(? as jsonb), now(), ?)
                        """).params(id, camera, type, payload, new byte[] {1}).update();
    }

    private static String stay(String episode, String phase, long episodeStartMs) {
        return "{\"phase\":\"" + phase + "\",\"episode_id\":\"" + episode + "\",\"episode_start_wall_ms\":\""
                + episodeStartMs + "\"}";
    }

    /** 영상과 대표 프레임을 실제로 올리고(수신의 put) 그 클립의 레코드를 돌려준다. */
    private ClipRecord uploadClip(String rep, List<String> extra) {
        String video = "clips/" + camera + "/" + rep + ".mp4";
        String frame = "keyframes/" + camera + "/" + rep + ".jpg";
        storage.put(video, VIDEO, "video/mp4");
        storage.put(frame, FRAME, "image/jpeg");
        return new ClipRecord(rep, camera, video, "video/mp4", VIDEO.length, Instant.ofEpochMilli(t - 3000),
                Instant.ofEpochMilli(t + 5000), Instant.ofEpochMilli(t), null, null, null, false, frame, extra);
    }

    private String segmentKey(String run, int index) {
        return "segments/" + camera + "/" + run + "/" + index + ".ts";
    }

    private void segment(String run, int index, long start, long end, List<String> episodes) {
        jdbc.sql("""
                        insert into recording_segments (camera_id, run_id, segment_index, start_wall_ms, end_wall_ms,
                                                        segment_end, content_type, init_size, total_bytes, object_key)
                        values (?, ?, ?, ?, ?, 1, 'video/mp2t', 0, 8, ?)
                        """).params(camera, run, index, start, end, segmentKey(run, index)).update();
        for (String ep : episodes) {
            jdbc.sql("insert into segment_episodes (camera_id, episode_id, run_id, segment_index) values (?, ?, ?, ?)")
                    .params(camera, ep, run, index).update();
        }
        storage.put(segmentKey(run, index), VIDEO, "video/mp2t");
    }

    private int count(String sql, Object... params) {
        return jdbc.sql(sql).params(params).query(Integer.class).single();
    }

    /** SSE 연결을 열고 받은 줄을 큐에 쌓는다(연결이 선 뒤에 돌아온다). */
    private BlockingQueue<String> openStream(String token) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/stream"))
                .header("Accept", "text/event-stream").header("Authorization", "Bearer " + token).GET().build();
        HttpResponse<Stream<String>> res = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build()
                .send(req, HttpResponse.BodyHandlers.ofLines());
        assertThat(res.statusCode()).isEqualTo(200);
        BlockingQueue<String> lines = new LinkedBlockingQueue<>();
        Thread reader = new Thread(() -> {
            try {
                res.body().forEach(lines::add);
            } catch (RuntimeException e) {
                // 테스트가 끝나 연결이 닫혔다
            }
        }, "sse-test-reader");
        reader.setDaemon(true);
        reader.start();
        return lines;
    }

    /** 이름이 name 인 SSE 이벤트의 data 줄. 10 s 안에 안 오면 실패. */
    private static String awaitSignal(BlockingQueue<String> lines, String name) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        boolean matched = false;
        while (System.nanoTime() < deadline) {
            String line = lines.poll(200, TimeUnit.MILLISECONDS);
            if (line == null) {
                continue;
            }
            if (line.startsWith("event:")) {
                matched = line.substring(6).trim().equals(name);
            } else if (matched && line.startsWith("data:")) {
                return line.substring(5).trim();
            }
        }
        throw new AssertionError("no SSE event named " + name);
    }
}
