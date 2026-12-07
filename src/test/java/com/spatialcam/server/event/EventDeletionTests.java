package com.spatialcam.server.event;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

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
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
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
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.RestClient;

import com.spatialcam.edge.event.v1.EventType;
import com.spatialcam.server.auth.AuthCookies;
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
@org.springframework.test.context.event.RecordApplicationEvents
class EventDeletionTests {

    /** 이 테스트 스레드에서 발행된 이벤트(보정 sweep 을 직접 부를 때의 profile.changed 종류 확인용). */
    @Autowired
    org.springframework.test.context.event.ApplicationEvents published;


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
    com.spatialcam.server.profile.ProfileService people;

    @Autowired
    com.spatialcam.server.profile.ProfileSyncStore sync;

    @Autowired
    SegmentGc gc;

    @Autowired
    TransactionTemplate tx;

    private RestClient http;
    private String alice;
    private String aliceName;
    private String camera;
    private String process;
    private long t;

    @BeforeEach
    void setUp() {
        http = RestClient.builder().baseUrl("http://localhost:" + port)
                .defaultStatusHandler(HttpStatusCode::isError, (req, res) -> { }).build();
        String name = "u" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        aliceName = name;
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
        String mallory = signUp("u" + UUID.randomUUID().toString().replace("-", "").substring(0, 12));

        assertThat(delete(alice, process + "-999")).isEqualTo(404);
        assertThat(delete(mallory, fall)).isEqualTo(404);          // 남의 것 — 없는 것과 같은 답
        assertThat(delete(null, fall)).isEqualTo(401);
        assertThat(delete(alice, "x".repeat(200))).isEqualTo(400);

        assertThat(status(alice, "/api/events/" + fall)).isEqualTo(200);
        assertThat(count("select count(*) from deleted_events where camera_id = ?", camera)).isZero();
        // 지운 뒤에도 남의 계정에는 404(지운 기록의 존재를 흘리지 않는다)
        assertThat(delete(alice, fall)).isEqualTo(204);
        assertThat(delete(mallory, fall)).isEqualTo(404);
    }

    /** 쿠키 인증에서는 다른 변경 요청처럼 CSRF 토큰이 있어야 한다. 지우면 안 읽음 수에서도 빠진다. */
    @Test
    void cookieSessionsNeedTheCsrfTokenAndTheUnreadCountDrops() {
        String fall = save(process + "-0", FALL, 4, t, null);
        save(process + "-1", FALL, 5, t + 1000, null);
        String cookie = AuthCookies.NAME + "=" + cookieValue(http.post().uri("/api/auth/login")
                .contentType(MediaType.APPLICATION_JSON).body(Map.of("username", aliceName, "password", PASSWORD))
                .retrieve().toEntity(Map.class), AuthCookies.NAME);
        String xsrf = cookieValue(http.get().uri("/api/auth/me").header(HttpHeaders.COOKIE, cookie)
                .retrieve().toEntity(Map.class), "XSRF-TOKEN");
        assertThat(unreadCount()).isEqualTo(2);

        int without = http.delete().uri("/api/events/" + fall).header(HttpHeaders.COOKIE, cookie)
                .retrieve().toBodilessEntity().getStatusCode().value();
        assertThat(without).isEqualTo(403);
        assertThat(status(alice, "/api/events/" + fall)).isEqualTo(200);

        int with = http.delete().uri("/api/events/" + fall).header(HttpHeaders.COOKIE, cookie + "; XSRF-TOKEN=" + xsrf)
                .header("X-XSRF-TOKEN", xsrf).retrieve().toBodilessEntity().getStatusCode().value();
        assertThat(with).isEqualTo(204);
        assertThat(status(alice, "/api/events/" + fall)).isEqualTo(404);
        assertThat(unreadCount()).isEqualTo(1);
    }

    /** 삭제 신호는 그 카메라의 주인에게만 간다. */
    @Test
    void otherAccountsDoNotGetTheDeletedSignal() throws Exception {
        String fall = save(process + "-0", FALL, 4, t, null);
        String mallory = signUp("u" + UUID.randomUUID().toString().replace("-", "").substring(0, 12));
        BlockingQueue<String> mine = openStream(alice);
        BlockingQueue<String> theirs = openStream(mallory);

        assertThat(delete(alice, fall)).isEqualTo(204);

        assertThat(awaitSignal(mine, "event.deleted")).contains(fall);   // 내 신호가 온 뒤에 남의 스트림을 본다
        assertThat(pollSignal(theirs, "event.deleted", Duration.ofMillis(1500))).isNull();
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
     * 한 이벤트가 자기 클립의 대표이면서 다른 클립에 연결돼 있고, 체류의 시작·종료가 각자 클립을 가진 경우(클립 잠금 여러 개):
     * 체류를 지우면 그 체류 이벤트들의 자기 클립은 지워지고, 연결만 돼 있던 남의 클립은 그 주인에게 그대로 남는다.
     */
    @Test
    void stayWithItsOwnClipsThatIsAlsoLinkedToAnotherClipLeavesThatClipAlone() {
        String ep = process + "-ep1";
        String fall = save(process + "-0", FALL, 4, t, null);
        String started = save(process + "-1", LOITERING, 3, t + 500, stay(ep, "LOITERING_PHASE_STARTED", t));
        String ended = save(process + "-2", LOITERING, 3, t + 30_000, stay(ep, "LOITERING_PHASE_ENDED", t));
        ClipRecord fallClip = uploadClip(fall, List.of(started));     // 쓰러짐 클립에 체류 시작이 연결돼 있다
        ClipRecord startedClip = uploadClip(started, List.of());      // 체류 시작은 자기 클립도 있다
        ClipRecord endedClip = uploadClip(ended, List.of());
        clips.save(fallClip);
        clips.save(startedClip);
        clips.save(endedClip);

        assertThat(delete(alice, started)).isEqualTo(204);
        purger.purge();

        assertThat(clipOf(fall)).isNotNull();
        assertThat(storage.read(fallClip.objectKey())).isPresent();
        assertThat(storage.read(fallClip.keyframeKey())).isPresent();
        assertThat(count("select count(*) from clip_event_links where clip_event_id = ?", fall)).isZero();
        assertThat(count("select count(*) from clips where event_id in (?, ?)", started, ended)).isZero();
        assertThat(storage.read(startedClip.objectKey())).isEmpty();
        assertThat(storage.read(endedClip.objectKey())).isEmpty();
        assertThat(storage.read(endedClip.keyframeKey())).isEmpty();
    }

    /**
     * 삭제는 지울 이벤트 자신의 클립 잠금을 clips 행이 없어도 잡는다(첫 수신과 겹치지 않게), 수신도 같은 잠금을 기다린다.
     * 시간에 기대지 않고 DB 에서 "부여되지 않은 advisory lock 요청" 을 확인한다.
     */
    @Test
    void deletionAndClipIngestWaitOnTheSameClipLock() throws Exception {
        String fall = save(process + "-0", FALL, 4, t, null);            // 클립은 아직 오지 않았다
        String other = save(process + "-1", FALL, 5, t, null);
        ClipRecord otherClip = uploadClip(other, List.of());
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch locked = new CountDownLatch(1);
        CompletableFuture<Void> holder = CompletableFuture.runAsync(() -> tx.executeWithoutResult(status -> {
            for (String id : List.of(fall, other)) {
                jdbc.sql("select pg_advisory_xact_lock(hashtextextended(?, 0))").param(ClipStore.lockKey(camera, id))
                        .query((rs, n) -> 1).list();
            }
            locked.countDown();
            try {
                release.await(20, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }));
        assertThat(locked.await(10, TimeUnit.SECONDS)).isTrue();

        CompletableFuture<Integer> deleting = CompletableFuture.supplyAsync(() -> delete(alice, fall));
        CompletableFuture<ClipStore.Saved> saving = CompletableFuture.supplyAsync(() -> clips.save(otherClip));
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (count("select count(*) from pg_locks where locktype = 'advisory' and not granted") < 2) {
            assertThat(deleting).as("deletion finished without the clip lock").isNotDone();
            assertThat(saving).as("clip save finished without the clip lock").isNotDone();
            assertThat(System.nanoTime()).isLessThan(deadline);
            Thread.sleep(20);
        }
        assertThat(status(alice, "/api/events/" + fall)).isEqualTo(200);   // 아직 지워지지 않았다
        release.countDown();
        holder.get(10, TimeUnit.SECONDS);

        assertThat(deleting.get(10, TimeUnit.SECONDS)).isEqualTo(204);
        assertThat(saving.get(10, TimeUnit.SECONDS)).isEqualTo(ClipStore.Saved.FIRST);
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
        assertThat(status(alice, "/api/events/" + a + "/hls/seg/" + run + "/2.ts")).as("deleted stay's segment url").isEqualTo(404);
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

    /**
     * 지운 체류만 쓰던 조각은 보존 기간(24 h)을 기다리지 않고 지워진다 — 삭제가 커밋되면 GC 가 스스로 한다. 단, 다른 체류의 영상일 수
     * 있는 조각은 남는다: 살아 있는 체류가 같이 적은 조각, 적히지는 않았지만 살아 있는 체류의 앞부분(시작 전 여유)인 조각, 이벤트가
     * 아직 오지 않은 체류가 같이 적은 조각, 뒤따르는 조각이 아직 오지 않은 조각, 방금 받은 조각. 다른 카메라의 같은 이름 체류도 무관.
     */
    @Test
    void segmentsUsedOnlyByDeletedStaysAreRemovedRightAwayAndNoOthers() throws Exception {
        String epA = process + "-epA";
        String epB = process + "-epB";
        String epUnknown = process + "-epLater";        // 이 체류의 이벤트는 아직 오지 않았다
        String a = save(process + "-0", LOITERING, 3, t + 1000, stay(epA, "LOITERING_PHASE_STARTED", t + 5_000));
        save(process + "-1", LOITERING, 3, t + 58_000, stay(epA, "LOITERING_PHASE_ENDED", t + 5_000));
        // B 는 22 s 에 시작 → 재생 창은 18 s 부터: 조각 1(10–20 s)은 B 를 적지 않았지만 B 의 앞부분이다
        String b = save(process + "-2", LOITERING, 7, t + 21_500, stay(epB, "LOITERING_PHASE_STARTED", t + 22_000));
        save(process + "-3", LOITERING, 7, t + 38_000, stay(epB, "LOITERING_PHASE_ENDED", t + 22_000));
        String run = process + "-r1";
        segment(run, 0, t, t + 10_000, List.of(epA));                         // 지운 체류만 → 지워진다
        segment(run, 1, t + 10_000, t + 20_000, List.of(epA));                // 지운 체류만 적혔지만 B 의 앞부분 → 남는다
        segment(run, 2, t + 20_000, t + 30_000, List.of(epA, epB));           // 살아 있는 체류와 같이
        segment(run, 3, t + 30_000, t + 40_000, List.of(epA, epB));
        segment(run, 4, t + 40_000, t + 50_000, List.of(epA));                // 뒤따르는 조각이 모자란다(60 s 까지뿐, 80 s 필요)
        segment(run, 5, t + 50_000, t + 60_000, List.of(epA));                // 뒤따르는 조각이 아직 없다(run 이 열려 있다)
        String closed = process + "-r2";
        segment(closed, 0, t + 100_000, t + 110_000, List.of(epA), 3);        // run 이 닫혔다(INTERRUPTED) → 지워진다
        String withUnknown = process + "-r4";                                 // 닫는 조각이 아직 모르는 체류를 적었다 → 앞 조각도 남는다
        segment(withUnknown, 0, t + 300_000, t + 310_000, List.of(epA));
        segment(withUnknown, 1, t + 310_000, t + 320_000, List.of(epA, epUnknown), 3);
        age(withUnknown);
        String fresh = process + "-r3";
        segment(fresh, 0, t + 200_000, t + 210_000, List.of(epA), 2);         // 닫혔지만 방금 받았다 → 다음에
        age(run);
        age(closed);
        String otherCamera = "cam-other-" + UUID.randomUUID();
        segmentOf(otherCamera, otherCamera + "-1-r1", 0, t, t + 10_000, List.of(epA), 2);   // 다른 카메라의 같은 문자열
        jdbc.sql("update recording_segments set received_at = now() - interval '10 minutes' where camera_id = ?")
                .param(otherCamera).update();
        String playlistB = "/api/events/" + b + "/hls/index.m3u8";
        String before = body(alice, playlistB);
        assertThat(before).contains("seg/" + run + "/1.ts", "seg/" + run + "/2.ts", "seg/" + run + "/3.ts");

        assertThat(delete(alice, a)).isEqualTo(204);

        // GC 를 부르지 않는다 — 삭제 커밋이 깨운다
        awaitSegments(run, List.of(1, 2, 3, 4, 5));
        awaitSegments(closed, List.of());
        purger.purge();
        assertThat(storage.read(segmentKey(run, 0))).isEmpty();
        assertThat(storage.read(segmentKey(closed, 0))).isEmpty();
        for (int kept : List.of(1, 2, 3, 4, 5)) {
            assertThat(storage.read(segmentKey(run, kept))).as("segment %d", kept).isPresent();
        }
        assertThat(segmentIndexes(fresh)).containsExactly(0);
        assertThat(count("select count(*) from recording_segments where camera_id = ?", otherCamera)).isEqualTo(1);
        assertThat(body(alice, playlistB)).as("the other stay's playlist is unchanged").isEqualTo(before);
        assertThat(status(alice, "/api/events/" + b + "/hls/seg/" + run + "/1.ts")).isEqualTo(200);
        assertThat(gc.sweepDeleted(camera)).isZero();
        assertThat(segmentIndexes(withUnknown)).containsExactly(0, 1);

        // 미뤄 둔 조각은 조건이 맞으면 다음 주기에 지워진다(적힘 행을 남겨 두었으므로 다시 판정된다)
        age(fresh);
        assertThat(gc.sweepDeleted(null)).isEqualTo(1);
        assertThat(segmentIndexes(fresh)).isEmpty();
        assertThat(count("select count(*) from recording_segments where camera_id = ?", otherCamera))
                .as("the same stay id on another camera is not a deleted stay").isEqualTo(1);

        // 엣지가 지워진 조각을 다시 보내면 다시 저장됐다가 다시 지워진다
        segment(closed, 0, t + 100_000, t + 110_000, List.of(epA), 2);
        age(closed);
        assertThat(gc.sweepDeleted(camera)).isEqualTo(1);
        purger.purge();
        assertThat(storage.read(segmentKey(closed, 0))).isEmpty();
        assertThat(body(alice, playlistB)).isEqualTo(before);
    }

    /**
     * 검토 12-07(조각): 엣지가 밀린 조각을 순서대로 올리는 중에는, 살아 있는 체류 B 를 적은 조각이 아직 오지 않았을 수 있다. 그때
     * 앞 조각은 "지운 체류 A 만 적힌 조각" 으로 보이지만 B 의 앞부분이다 — 뒤 조각이 올 때까지 지우지 않고, 온 뒤에는 B 의 창에
     * 걸려 남는다. B 의 이벤트가 이미 와 있든 조각보다 늦게 오든 같다.
     */
    @Test
    void aSegmentIsNotRemovedBeforeTheSegmentsThatWouldNameALiveStayHaveArrived() {
        for (boolean metaFirst : List.of(true, false)) {
            String tag = metaFirst ? "m" : "s";
            String epA = process + "-epA" + tag;
            String epB = process + "-epB" + tag;
            String a = save(process + "-" + tag + "0", LOITERING, 3, t + 1000, stay(epA, "LOITERING_PHASE_STARTED", t + 2_000));
            String run = process + "-r" + (metaFirst ? 1 : 2);
            segment(run, 0, t, t + 10_000, List.of(epA));          // B 는 8 s 에 시작하지만 아직 판정 전이라 적히지 않았다
            age(run);
            assertThat(delete(alice, a)).isEqualTo(204);
            String b = process + "-" + tag + "2";
            if (metaFirst) {
                save(b, LOITERING, 7, t + 7_500, stay(epB, "LOITERING_PHASE_STARTED", t + 8_000));
            }

            assertThat(gc.sweepDeleted(camera)).as("later segments have not arrived (metaFirst=%s)", metaFirst).isZero();
            assertThat(segmentIndexes(run)).containsExactly(0);

            segment(run, 1, t + 10_000, t + 20_000, List.of(epA, epB));   // 밀린 조각들이 도착한다
            segment(run, 2, t + 20_000, t + 30_000, List.of(epB));
            segment(run, 3, t + 30_000, t + 40_000, List.of(epB));
            segment(run, 4, t + 40_000, t + 50_000, List.of(epB), 2);
            age(run);
            assertThat(gc.sweepDeleted(camera)).as("B is named by the next segments (metaFirst=%s)", metaFirst).isZero();
            assertThat(segmentIndexes(run)).containsExactly(0, 1, 2, 3, 4);

            if (!metaFirst) {
                save(b, LOITERING, 7, t + 7_500, stay(epB, "LOITERING_PHASE_STARTED", t + 8_000));   // 메타가 조각보다 늦게
                assertThat(gc.sweepDeleted(camera)).isZero();
            }
            save(process + "-" + tag + "3", LOITERING, 7, t + 45_000, stay(epB, "LOITERING_PHASE_ENDED", t + 8_000));
            assertThat(body(alice, "/api/events/" + b + "/hls/index.m3u8")).as("no hole at the start of the live stay")
                    .contains("seg/" + run + "/0.ts", "seg/" + run + "/1.ts", "seg/" + run + "/4.ts");
        }
    }

    /**
     * "뒤따르는 조각" 범위(lead-in, 기본 30 s)의 경계와 빈칸. 아직 모르는 체류가 조각 끝 + 30 s 안의 조각에 적혀 있으면 남기고, 그
     * 바로 뒤 조각에 처음 적혀 있으면 지운다. 다음 번호의 조각이 빠져 있으면(순서가 뒤바뀐 도착) 그 뒤 조각이 run 을 닫았어도 남긴다.
     */
    @Test
    void theFollowUpRangeHasAnEdgeAndAMissingIndexKeepsTheSegment() {
        String epA = process + "-epA";
        String epUnknown = process + "-epLater";
        String a = save(process + "-0", LOITERING, 3, t + 1000, stay(epA, "LOITERING_PHASE_STARTED", t + 2_000));
        String run = process + "-r1";
        segment(run, 0, t, t + 10_000, List.of(epA));                         // 범위 = 조각 1–3(40 s 까지) → 지워진다
        segment(run, 1, t + 10_000, t + 20_000, List.of(epA));                // 범위 = 조각 2–4 → 조각 4 의 모르는 체류 때문에 남는다
        segment(run, 2, t + 20_000, t + 30_000, List.of(epA));
        segment(run, 3, t + 30_000, t + 40_000, List.of(epA));
        segment(run, 4, t + 40_000, t + 50_000, List.of(epA, epUnknown));
        String gap = process + "-r2";
        segment(gap, 0, t + 100_000, t + 110_000, List.of(epA));              // 조각 1 이 아직 없다 → 남는다
        segment(gap, 2, t + 120_000, t + 130_000, List.of(epA), 2);           // 스스로 run 을 닫는다 → 지워진다
        age(run);
        age(gap);

        assertThat(delete(alice, a)).isEqualTo(204);
        gc.sweepDeleted(camera);   // 삭제가 깨운 실행과 겹쳐도 결과는 같다(직렬)

        assertThat(segmentIndexes(run)).containsExactly(1, 2, 3, 4);
        assertThat(segmentIndexes(gap)).containsExactly(0);
        assertThat(gc.sweepDeleted(camera)).isZero();
    }

    // ───────────────────────── 처음 보는 사람 감지 ─────────────────────────

    /**
     * 이름 없는 후보의 감지를 지우면: 이벤트·얼굴 사진·Re-ID 벡터가 지워지고 후보 목록에서 빠지며 등록 대상이 될 수 없다. 감지 행의
     * 뼈대(카메라·로컬 id·시각)는 남는다 — 다른 이벤트의 이름 풀이가 그 행을 본다.
     */
    @Test
    void deletingAnUnnamedDetectionRemovesTheCandidateItsPhotoAndItsVector() throws Exception {
        long owner = ownerId();
        String gone = detection(process + "-0", "unknown-1", t);
        String kept = detection(process + "-1", "unknown-2", t + 1000);
        assertThat(candidateIds(owner)).contains(gone, kept);
        String mallory = signUp("u" + UUID.randomUUID().toString().replace("-", "").substring(0, 12));
        assertThat(delete(mallory, gone)).as("another account").isEqualTo(404);
        assertThat(candidateIds(owner)).contains(gone);
        assertThat(storage.read("snapshots/" + gone + ".jpg")).isPresent();

        assertThat(delete(alice, gone)).isEqualTo(204);

        assertThat(status(alice, "/api/events/" + gone)).isEqualTo(404);
        assertThat(candidateIds(owner)).contains(kept).doesNotContain(gone);
        assertThat(jdbc.sql("select local_id || '|' || snapshot_status || '|' || (embedding is null) from unknowns where event_id = ?")
                .param(gone).query(String.class).single()).isEqualTo("unknown-1|deleted|true");
        awaitNoObject("snapshots/" + gone + ".jpg");               // 삭제가 사진 정리를 깨운다
        assertThat(storage.read("snapshots/" + kept + ".jpg")).isPresent();
        assertThatThrownBy(() -> people.register(owner, "누군가", List.of(gone)))
                .isInstanceOf(com.spatialcam.server.common.NotFoundException.class);
        assertThat(delete(alice, gone)).isEqualTo(204);
        assertThat(events.saveIfAbsent(event(gone, UNKNOWN, 5, t, null))).as("a resend is not stored").isFalse();

        // 삭제와 겹쳐 다시 들어간 감지 이벤트(저장 문장의 확인을 거치지 않은 행)는 보정이 지운다
        insertRaw(gone, UNKNOWN, null);
        assertThat(deletion.sweep()).isEqualTo(1);
        assertThat(count("select count(*) from events where event_id = ?", gone)).isZero();

        // 엣지도 그 로컬 unknown 을 잊는다: 프로필 동기화가 Remove(unknown-1) 를 한 번 낸다(같은 감지를 다시 지워도 한 번)
        assertThat(count("select count(*) from unknown_removals where camera_id = ?", camera)).isEqualTo(1);
        assertThat(sync.changes(camera, 0, 100).changes())
                .extracting(c -> c.profileId() + "|" + c.deleted() + "|" + c.rebuildVersion())
                .containsExactly("unknown-1|true|0");
    }

    /**
     * 엣지가 잊게 하는 것은 "그 로컬 id 의 가장 최근 감지" 를 지울 때만이다. 같은 번호의 더 나중 감지가 있으면(번호가 다른 사람에게
     * 다시 쓰임) 기록하지 않는다. 사람에 합쳐진 감지를 지울 때도 기록하지 않는다(그 사람은 다시 만들기로 간다).
     */
    @Test
    void onlyTheLatestDetectionOfALocalIdMakesTheEdgeForgetIt() {
        long owner = ownerId();
        String old = detection(process + "-0", "unknown-1", t);
        detection(process + "-1", "unknown-1", t + 60_000);                          // 같은 번호의 나중 감지(이름 없음)
        String merged = detection(process + "-2", "unknown-2", t + 1000, 2);
        String other = detection(process + "-3", "unknown-3", t + 2000, 3);
        people.register(owner, "어머니", List.of(merged, other));

        assertThat(delete(alice, old)).isEqualTo(204);
        assertThat(delete(alice, merged)).isEqualTo(204);

        assertThat(count("select count(*) from unknown_removals where camera_id = ?", camera)).isZero();
        assertThat(sync.changes(camera, 1, 100).changes()).as("only the rebuild of the person")
                .allMatch(c -> !c.profileId().startsWith("unknown-"));
    }

    /**
     * 검토 12-08 nit 2: 엣지 로컬 unknown 형식이 아닌 local id(기기가 등록된 사람의 id "p-…" 를 보냄)의 감지를 지워도 기록하지
     * 않는다 — 그 Remove 가 엣지에서 등록된 사람을 지우면 안 된다.
     */
    @Test
    void aDetectionWhoseLocalIdIsNotALocalUnknownLeavesNoRemoval() {
        long owner = ownerId();
        String registered = people.register(owner, "어머니", List.of(detection(process + "-0", "unknown-1", t))).profileId();
        String odd = detection(process + "-1", registered, t + 1000);

        assertThat(delete(alice, odd)).isEqualTo(204);

        assertThat(count("select count(*) from unknown_removals where camera_id = ?", camera)).isZero();
        assertThat(sync.changes(camera, 0, 100).changes()).noneMatch(c -> c.deleted());
    }

    /**
     * 검토 12-08 nit 4: 사람에서 뺀(detach) 후보는 이름 없는 후보다 — 그 감지를 지우면 다른 후보와 같이 엣지가 잊을 기록이 생긴다
     * (설계대로. 엣지가 그 unknown 을 합칠 때 이미 흡수했으면 Remove 는 없는 id 라 무시된다).
     */
    @Test
    void deletingADetachedCandidateMakesTheEdgeForgetIt() {
        long owner = ownerId();
        String kept = detection(process + "-0", "unknown-1", t, 1);
        String detached = detection(process + "-1", "unknown-2", t + 1000, 2);
        String person = people.register(owner, "어머니", List.of(kept, detached)).profileId();
        people.detach(owner, person, detached);
        long before = versionOf(person);

        assertThat(delete(alice, detached)).isEqualTo(204);

        assertThat(jdbc.sql("select local_id || '|' || event_id from unknown_removals where camera_id = ?").param(camera)
                .query(String.class).list()).containsExactly("unknown-2|" + detached);
        assertThat(sync.changes(camera, before, 100).changes())
                .extracting(c -> c.profileId() + "|" + c.deleted() + "|" + c.rebuildVersion())
                .containsExactly("unknown-2|true|0");
    }

    /**
     * 감지 행을 남기는 이유: 다른 이벤트의 이름은 "같은 로컬 id 의, 그 시각 이전 최신 감지" 로 푼다. 번호가 다른 사람에게 다시
     * 쓰인 뒤의 감지를 지워도, 그 뒤 이벤트가 예전 사람의 이름으로 바뀌면 안 된다.
     */
    @Test
    void deletingADetectionDoesNotChangeTheNamesOfOtherEvents() {
        long owner = ownerId();
        String early = detection(process + "-0", "unknown-1", t);
        people.register(owner, "어머니", List.of(early));
        String reused = detection(process + "-1", "unknown-1", t + 60_000);       // 같은 번호가 다른 사람에게(이름 없음)
        String between = saveBy(process + "-2", "unknown-1", t + 30_000);
        String after = saveBy(process + "-3", "unknown-1", t + 90_000);
        assertThat(body(alice, "/api/events/" + between)).contains("\"personName\":\"어머니\"");
        assertThat(body(alice, "/api/events/" + after)).contains("\"personName\":null");

        assertThat(delete(alice, reused)).isEqualTo(204);

        assertThat(body(alice, "/api/events/" + between)).contains("\"personName\":\"어머니\"");
        assertThat(body(alice, "/api/events/" + after)).as("still unnamed - not the earlier person")
                .contains("\"personName\":null");
    }

    /** 쓰러짐 이벤트, 주체가 그 로컬 id 의 사람. */
    private String saveBy(String id, String localId, long atMs) {
        assertThat(events.saveIfAbsent(new EventRecord(id, camera, FALL, 4, 0, null, null, null, null, localId, false, null,
                Instant.ofEpochMilli(atMs), new byte[] {1}, List.of(), List.of(), atMs))).isTrue();
        return id;
    }

    /**
     * 사람에 합쳐진 뒤 지운 감지: 대표가 아닌 사진을 지우면 고른 사진·원형 영역은 그대로다. 그 뒤 다른 후보를 합쳐도 지운 사진이
     * 대표로 돌아오지 않는다. 지운 감지를 그 사람에서 빼면 Re-ID 벡터도 지워지고 후보 목록으로 돌아오지 않는다.
     */
    @Test
    void aDeletedDetectionNeverComesBackAsAPhotoOrACandidate() {
        long owner = ownerId();
        String first = detection(process + "-0", "unknown-1", t);
        String latest = detection(process + "-1", "unknown-2", t + 5000);
        String person = people.register(owner, "어머니", List.of(first, latest)).profileId();
        people.pinSnapshot(owner, person, first, new com.spatialcam.server.profile.SnapshotCrop(0.1, 0.1, 0.5, 0.5));

        assertThat(delete(alice, latest)).isEqualTo(204);
        assertThat(photoOf(person)).as("the chosen photo and its circle stay").isEqualTo("snapshots/" + first + ".jpg|" + first + "|true");

        people.unpinSnapshot(owner, person);
        String third = save(process + "-2", UNKNOWN, 5, t + 1000, null);
        unknownRow(third, "unknown-3", t + 1000, "pending");                       // 사진이 아직 없는 후보
        people.attach(owner, person, List.of(third));
        assertThat(photoOf(person)).as("the deleted photo (the most recent one) is not picked again")
                .startsWith("snapshots/" + first + ".jpg|");

        people.detach(owner, person, latest);
        assertThat(jdbc.sql("select (profile_id is null) || '|' || (embedding is null) from unknowns where event_id = ?")
                .param(latest).query(String.class).single()).isEqualTo("true|true");
        assertThat(candidateIds(owner)).doesNotContain(latest);
    }

    /**
     * 지우는 사이(프로필을 잠근 뒤, 감지 행을 잠그기 전) 그 감지가 다른 사람에 합쳐지면 409 — 잠그지 않은 프로필의 대표 사진을
     * 건드리지 않는다. 아무것도 지워지지 않았고, 다시 보내면 지워진다.
     */
    @Test
    void aDetectionMergedIntoAPersonWhileItIsBeingDeletedAnswers409() throws Exception {
        long owner = ownerId();
        String member = detection(process + "-0", "unknown-1", t);
        String person = people.register(owner, "어머니", List.of(member)).profileId();
        String loose = detection(process + "-1", "unknown-2", t + 1000);

        java.util.concurrent.CompletableFuture<Integer> answer = tx.execute(status -> {
            jdbc.sql("select 1 from unknowns where event_id = ? for update").param(loose).query(Integer.class).single();
            java.util.concurrent.CompletableFuture<Integer> request =
                    java.util.concurrent.CompletableFuture.supplyAsync(() -> delete(alice, loose));
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            // pg_locks 로 본다 — pg_stat_activity 는 트랜잭션 안에서 첫 조회 결과가 고정된다
            while (jdbc.sql("select count(*) from pg_locks where not granted and locktype in ('transactionid', 'tuple')")
                    .query(Integer.class).single() == 0) {
                assertThat(System.nanoTime()).as("the deletion never waited for the detection row").isLessThan(deadline);
                try {
                    Thread.sleep(20);
                } catch (InterruptedException e) {
                    throw new IllegalStateException(e);
                }
            }
            jdbc.sql("update unknowns set profile_id = ? where event_id = ?").params(person, loose).update();
            return request;
        });

        assertThat(answer.get(10, TimeUnit.SECONDS)).isEqualTo(409);
        assertThat(status(alice, "/api/events/" + loose)).isEqualTo(200);
        assertThat(count("select count(*) from deleted_events where event_id = ?", loose)).isZero();
        assertThat(delete(alice, loose)).isEqualTo(204);
    }

    /**
     * 사람에 합쳐진 감지를 지우면: 사진과 Re-ID 벡터가 지워지고, 그 사람의 대표 벡터는 남은 감지로 다시 계산된다 — 엣지가 그 사람을
     * 다시 만들도록 동기화가 Remove + Upsert 쌍을 낸다. 사람(이름)과 다른 이벤트의 이름은 그대로다. 그 사진이 대표 사진(고른 것)
     * 이었으면 남은 사진으로 바뀐다. 마지막 감지를 지우면 대표 벡터는 그대로 두고(다시 만들지 않는다) 대표 사진만 없어진다.
     */
    @Test
    void deletingADetectionOfANamedPersonRebuildsThePersonFromTheRemainingOnes() throws Exception {
        long owner = ownerId();
        String first = detection(process + "-0", "unknown-1", t, 1);
        String second = detection(process + "-1", "unknown-2", t + 1000, 2);
        String person = people.register(owner, "어머니", List.of(first, second)).profileId();
        people.pinSnapshot(owner, person, first, new com.spatialcam.server.profile.SnapshotCrop(0.1, 0.1, 0.5, 0.5));
        String named = saveBy(process + "-5", "unknown-1", t + 2000);
        assertThat(vectorAxes(person)).isEqualTo("1,2");
        long before = versionOf(person);
        assertThat(photoOf(person)).isEqualTo("snapshots/" + first + ".jpg|" + first + "|true");

        assertThat(delete(alice, first)).isEqualTo(204);

        assertThat(vectorAxes(person)).as("mean of the remaining detection").isEqualTo("2");
        assertThat(photoOf(person)).as("photo moved, pin and circle cleared")
                .isEqualTo("snapshots/" + second + ".jpg|null|false");
        assertThat(versionOf(person)).isEqualTo(before + 1);
        assertThat(jdbc.sql("select name || '|' || deleted || '|' || (rebuild_version = version) from profiles where profile_id = ?")
                .param(person).query(String.class).single()).isEqualTo("어머니|false|true");
        assertThat(jdbc.sql("select profile_id || '|' || snapshot_status || '|' || (embedding is null) from unknowns where event_id = ?")
                .param(first).query(String.class).single()).isEqualTo(person + "|deleted|true");
        // 엣지 동기화: 그 사람을 지우고 남은 감지의 벡터로 다시 만든다
        var changes = sync.changes(camera, before, 100).changes();
        assertThat(changes).extracting(c -> c.profileId() + (c.deleted() ? " remove " : " upsert ") + (c.rebuildVersion() > 0)
                + " " + c.subEmbeddings().size()).containsExactly(person + " remove true 0", person + " upsert true 1");
        assertThat(body(alice, "/api/events/" + named)).as("events of that local id keep the name")
                .contains("\"personName\":\"어머니\"");
        var linked = people.listLinked(owner, person);
        assertThat(linked).filteredOn(l -> l.eventId().equals(first)).singleElement()
                .satisfies(l -> assertThat(l.snapshotUrl()).isNull());
        assertThat(linked).filteredOn(l -> l.eventId().equals(second)).singleElement()
                .satisfies(l -> assertThat(l.representative()).isTrue());
        assertThatThrownBy(() -> people.pinSnapshot(owner, person, first))
                .isInstanceOf(com.spatialcam.server.common.ConflictException.class);
        awaitNoObject("snapshots/" + first + ".jpg");
        assertThat(storage.read("snapshots/" + second + ".jpg")).isPresent();

        // 마지막 감지: 대표 벡터를 만들 감지가 남지 않는다 — 저장된 대표 벡터를 유지하고 다시 만들지 않는다
        String state = profileState(person);
        assertThat(delete(alice, second)).isEqualTo(204);
        assertThat(photoOf(person)).isEqualTo("null|null|false");
        assertThat(profileState(person)).as("vector, version and rebuild marker untouched").isEqualTo(state);
        assertThat(vectorAxes(person)).isEqualTo("2");
        assertThat(count("select count(*) from unknowns where profile_id = ? and embedding is not null", person)).isZero();
        assertThat(sync.changes(camera, before + 1, 100).changes()).isEmpty();
        assertThat(people.list(owner)).extracting(r -> r.profileId()).contains(person);
    }

    /** 삭제와 겹쳐 다시 들어간 합쳐진 감지의 이벤트(보정 경로)도 같은 처리를 받는다 — 벡터 삭제 + 다시 계산. */
    @Test
    void theCorrectionSweepRebuildsThePersonToo() {
        long owner = ownerId();
        String first = detection(process + "-0", "unknown-1", t, 1);
        String second = detection(process + "-1", "unknown-2", t + 1000, 2);
        String person = people.register(owner, "어머니", List.of(first, second)).profileId();
        long before = versionOf(person);
        jdbc.sql("insert into deleted_events (event_id, camera_id) values (?, ?)").params(first, camera).update();   // 지운 기록만 먼저

        assertThat(deletion.sweep()).isEqualTo(1);

        assertThat(count("select count(*) from events where event_id = ?", first)).isZero();
        assertThat(vectorAxes(person)).isEqualTo("2");
        assertThat(versionOf(person)).isEqualTo(before + 1);
        assertThat(jdbc.sql("select snapshot_status || '|' || (embedding is null) from unknowns where event_id = ?")
                .param(first).query(String.class).single()).isEqualTo("deleted|true");
    }

    /**
     * 그 사람을 바꾸는 다른 요청(합치기·빼기)과 겹치면 삭제는 프로필 잠금을 기다렸다가, 그 요청이 끝난 뒤의 상태로 다시 계산한다.
     * 여기서는 다른 요청이 프로필을 잠근 채 감지 하나를 빼는 것을 흉내 낸다 — 삭제 뒤의 대표 벡터에 그 뺀 감지가 들어가면 안 된다.
     */
    @Test
    void aDeletionWaitsForAnotherChangeOfThePersonAndUsesItsResult() throws Exception {
        long owner = ownerId();
        String first = detection(process + "-0", "unknown-1", t, 1);
        String second = detection(process + "-1", "unknown-2", t + 1000, 2);
        String third = detection(process + "-2", "unknown-3", t + 2000, 3);
        String person = people.register(owner, "어머니", List.of(first, second, third)).profileId();
        assertThat(vectorAxes(person)).isEqualTo("1,2,3");

        java.util.concurrent.CompletableFuture<Integer> answer = tx.execute(status -> {
            jdbc.sql("select 1 from profiles where profile_id = ? for update").param(person).query(Integer.class).single();
            java.util.concurrent.CompletableFuture<Integer> request =
                    java.util.concurrent.CompletableFuture.supplyAsync(() -> delete(alice, first));
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (jdbc.sql("select count(*) from pg_locks where not granted and locktype in ('transactionid', 'tuple')")
                    .query(Integer.class).single() == 0) {
                assertThat(System.nanoTime()).as("the deletion never waited for the profile").isLessThan(deadline);
                try {
                    Thread.sleep(20);
                } catch (InterruptedException e) {
                    throw new IllegalStateException(e);
                }
            }
            jdbc.sql("update unknowns set profile_id = null, detached_from = ? where event_id = ?").params(person, second).update();
            return request;
        });

        assertThat(answer.get(10, TimeUnit.SECONDS)).isEqualTo(204);
        assertThat(vectorAxes(person)).as("neither the deleted nor the detached detection").isEqualTo("3");
    }

    /** 삭제가 끝난 뒤에 감지 행이 들어온 경우(수신과 겹침): 이벤트 없는 후보로 남지 않게 보정이 같은 처리를 한다. */
    @Test
    void aDetectionRowWrittenAfterTheDeletionIsCleanedByTheSweep() {
        long owner = ownerId();
        String id = save(process + "-0", UNKNOWN, 5, t, null);
        assertThat(delete(alice, id)).isEqualTo(204);
        unknownRow(id, "unknown-1", t, "pending");
        assertThat(candidateIds(owner)).contains(id);

        deletion.sweep();

        assertThat(candidateIds(owner)).doesNotContain(id);
        assertThat(jdbc.sql("select snapshot_status || '|' || (embedding is null) from unknowns where event_id = ?")
                .param(id).query(String.class).single()).isEqualTo("deleted|true");
    }

    /**
     * 검토 12-07: 마지막 감지를 지워 저장된 벡터만 남은 사람에게 새 감지를 합치면, 엣지가 그 사람을 새 벡터로 다시 만들어야 한다 —
     * 안 그러면 엣지는 이름만 갱신하고 지운 감지에서 온 벡터를 계속 쓴다. 평소의 합치기는 다시 만들지 않는다.
     */
    @Test
    void mergingIntoAPersonLeftWithoutAnyDetectionVectorRebuildsThemOnTheEdge() {
        long owner = ownerId();
        String only = detection(process + "-0", "unknown-1", t, 1);
        String person = people.register(owner, "어머니", List.of(only)).profileId();
        assertThat(delete(alice, only)).isEqualTo(204);
        assertThat(vectorAxes(person)).as("kept: nothing left to compute from").isEqualTo("1");
        long kept = versionOf(person);
        assertThat(rebuildOf(person)).isEqualTo("-");

        String fresh = detection(process + "-1", "unknown-2", t + 1000, 2);
        people.attach(owner, person, List.of(fresh));

        assertThat(vectorAxes(person)).isEqualTo("2");
        assertThat(rebuildOf(person)).isEqualTo(String.valueOf(versionOf(person)));
        assertThat(sync.changes(camera, kept, 100).changes())
                .extracting(c -> (c.deleted() ? "remove " : "upsert ") + (c.rebuildVersion() > 0))
                .containsExactly("remove true", "upsert true");
        // 평소의 합치기(벡터를 가진 감지가 이미 있음)는 다시 만들지 않는다
        String rebuilt = rebuildOf(person);
        people.attach(owner, person, List.of(detection(process + "-2", "unknown-3", t + 2000, 3)));
        assertThat(rebuildOf(person)).isEqualTo(rebuilt);
        // 지운 감지는 "남은 후보" 로 세지 않는다
        people.detach(owner, person, fresh);
        assertThatThrownBy(() -> people.detach(owner, person, process + "-2"))
                .isInstanceOf(com.spatialcam.server.common.ConflictException.class);
    }

    /**
     * 벡터가 없던 감지를 지우면 그 사람의 대표 벡터에 보탠 것이 없으므로 다시 만들지 않는다(사진만 옮긴다). 반대로 벡터를 가진
     * 감지를 지웠는데 남은 감지에 벡터가 없으면 저장된 대표 벡터를 유지한다(예외 — 마지막 감지가 아니어도).
     */
    @Test
    void aDetectionWithoutAVectorChangesNothingAndNoVectorLeftKeepsTheStoredOne() {
        long owner = ownerId();
        String withVector = detection(process + "-0", "unknown-1", t, 1);
        String bare = detection(process + "-1", "unknown-2", t + 1000, 2);
        String bare2 = detection(process + "-2", "unknown-3", t + 2000, 3);
        jdbc.sql("update unknowns set embedding = null where event_id in (?, ?)").params(bare, bare2).update();
        String person = people.register(owner, "어머니", List.of(withVector, bare, bare2)).profileId();
        assertThat(photoOf(person)).startsWith("snapshots/" + bare2 + ".jpg|");
        String state = profileState(person);

        assertThat(delete(alice, bare2)).isEqualTo(204);
        assertThat(profileState(person)).as("no vector contributed: version and rebuild marker untouched").isEqualTo(state);
        assertThat(photoOf(person)).startsWith("snapshots/" + bare + ".jpg|");

        assertThat(delete(alice, withVector)).isEqualTo(204);
        assertThat(profileState(person)).as("the remaining detection has no vector: stored vector kept").isEqualTo(state);
        assertThat(vectorAxes(person)).isEqualTo("1");
        assertThat(count("select count(*) from unknowns where profile_id = ? and embedding is not null", person)).isZero();
    }

    /**
     * 검토 12-08 nit A: 처음부터 벡터 없는 감지로 등록된 사람은 저장된 대표 벡터도 없다 — 지운 감지에서 온 벡터가 엣지에 남아 있을
     * 수 없으므로, 새 감지를 합쳐도 평소의 합치기다(엣지가 쌓은 관측을 버리고 다시 만들지 않는다).
     */
    @Test
    void mergingIntoAPersonRegisteredWithoutVectorsDoesNotRebuild() {
        long owner = ownerId();
        String bare = detection(process + "-0", "unknown-1", t, 1);
        jdbc.sql("update unknowns set embedding = null where event_id = ?").param(bare).update();
        String person = people.register(owner, "어머니", List.of(bare)).profileId();
        long before = versionOf(person);

        people.attach(owner, person, List.of(detection(process + "-1", "unknown-2", t + 1000, 2)));

        assertThat(vectorAxes(person)).isEqualTo("2");
        assertThat(rebuildOf(person)).isEqualTo("-");
        assertThat(sync.changes(camera, before, 100).changes())
                .extracting(c -> (c.deleted() ? "remove " : "upsert ") + c.rebuildVersion())
                .containsExactly("upsert 0");
    }

    /**
     * 검토 12-08 nit A·C: 벡터를 가진 감지 둘이 남았는데 서로 상쇄해 평균이 없으면(남은 벡터 = +e1, −e1) 저장된 대표 벡터를 유지한다
     * (version·다시 만들기 표시 그대로). 그 벡터는 지운 감지의 것이므로, 다음 합치기는 엣지에서 그 사람을 새 벡터로 다시 만든다.
     */
    @Test
    void aCancelledMeanKeepsTheStoredVectorAndTheNextMergeRebuilds() {
        long owner = ownerId();
        String plus = detection(process + "-0", "unknown-1", t, 1);
        String minus = detection(process + "-1", "unknown-2", t + 1000, 1);
        vector(minus, 512, 1, -1);
        String third = detection(process + "-2", "unknown-3", t + 2000, 2);
        String person = people.register(owner, "어머니", List.of(plus, minus, third)).profileId();
        assertThat(vectorAxes(person)).isEqualTo("2");
        String state = profileState(person);

        assertThat(delete(alice, third)).isEqualTo(204);

        assertThat(profileState(person)).as("remaining vectors cancel out: stored vector kept").isEqualTo(state);
        assertThat(jdbc.sql("select (embedding is null) from unknowns where event_id = ?").param(third)
                .query(Boolean.class).single()).isTrue();
        long kept = versionOf(person);

        people.attach(owner, person, List.of(detection(process + "-3", "unknown-4", t + 3000, 3)));

        assertThat(vectorAxes(person)).isEqualTo("3");
        assertThat(rebuildOf(person)).isEqualTo(String.valueOf(versionOf(person)));
        assertThat(sync.changes(camera, kept, 100).changes())
                .extracting(c -> (c.deleted() ? "remove " : "upsert ") + (c.rebuildVersion() > 0))
                .containsExactly("remove true", "upsert true");
    }

    /**
     * 검토 12-08 nit C: 남은 감지의 벡터가 다른 차원(다른 모델)이면 엣지가 쓸 수 있는 평균을 못 만든다 — 저장된 대표 벡터 유지.
     * 다음 합치기(엣지 차원 벡터)는 다시 만든다.
     */
    @Test
    void aRemainingVectorOfAnotherDimensionKeepsTheStoredVector() {
        long owner = ownerId();
        String edge = detection(process + "-0", "unknown-1", t, 1);
        String other = detection(process + "-1", "unknown-2", t + 1000, 2);
        vector(other, 256, 2, 1);
        String person = people.register(owner, "어머니", List.of(edge, other)).profileId();
        assertThat(vectorAxes(person)).as("the 256-d vector is not mixed in").isEqualTo("1");
        String state = profileState(person);

        assertThat(delete(alice, edge)).isEqualTo(204);

        assertThat(profileState(person)).as("only a 256-d vector left: stored vector kept").isEqualTo(state);
        long kept = versionOf(person);
        people.attach(owner, person, List.of(detection(process + "-2", "unknown-3", t + 2000, 3)));
        assertThat(vectorAxes(person)).isEqualTo("3");
        assertThat(rebuildOf(person)).isEqualTo(String.valueOf(versionOf(person)));
        assertThat(sync.changes(camera, kept, 100).changes()).extracting(c -> c.deleted() ? "remove" : "upsert")
                .containsExactly("remove", "upsert");
    }

    /**
     * 검토 12-08 nit B: 이벤트를 지운 합쳐진 감지를 그 사람에서 빼면 평균은 그대로다(이미 재료가 아니다) — 다시 만들기 표시를 새로
     * 남기지 않는다. 연결은 끊기고 벡터는 지워진다.
     */
    @Test
    void detachingADeletedDetectionDoesNotRebuildAgain() {
        long owner = ownerId();
        String gone = detection(process + "-0", "unknown-1", t, 1);
        String second = detection(process + "-1", "unknown-2", t + 1000, 2);
        String third = detection(process + "-2", "unknown-3", t + 2000, 3);
        String person = people.register(owner, "어머니", List.of(gone, second, third)).profileId();
        assertThat(delete(alice, gone)).isEqualTo(204);
        String rebuilt = rebuildOf(person);
        assertThat(rebuilt).isEqualTo(String.valueOf(versionOf(person)));
        long before = versionOf(person);

        people.detach(owner, person, gone);

        assertThat(rebuildOf(person)).isEqualTo(rebuilt);
        assertThat(vectorAxes(person)).isEqualTo("2,3");
        assertThat(jdbc.sql("select (profile_id is null) || '|' || (embedding is null) from unknowns where event_id = ?")
                .param(gone).query(String.class).single()).isEqualTo("true|true");
        assertThat(sync.changes(camera, before, 100).changes())
                .extracting(c -> (c.deleted() ? "remove " : "upsert ") + c.rebuildVersion())
                .containsExactly("upsert " + rebuilt);
    }

    /** 감지 행의 Re-ID 벡터 = dim 차원에서 axis 번 축만 sign(±1). */
    private void vector(String eventId, int dim, int axis, int sign) {
        jdbc.sql("""
                        update unknowns set embedding =
                            (select array_agg((case when i = :axis then :sign else 0 end)::real order by i) from generate_series(1, :dim) i)
                        where event_id = :id
                        """).param("axis", axis).param("sign", sign).param("dim", dim).param("id", eventId).update();
    }

    /**
     * 보정이 한 번에 여러 감지를 처리할 때: 같은 사람의 감지 둘은 한 번만 다시 만들고(둘 다 빠진 평균), 다른 사람은 따로, 마지막
     * 감지를 잃은 사람은 벡터를 유지한다. 이벤트 없이 감지 행만 늦게 들어와 사람에 붙어 있던 것도 같은 한 번에 처리된다.
     * 알림 종류: 다시 만든 사람은 detached, 사진만 바뀐 사람은 snapshot.
     */
    @Test
    void oneSweepHandlesSeveralDetectionsOfSeveralPeople() {
        long owner = ownerId();
        String a1 = detection(process + "-0", "unknown-1", t, 1);
        String a2 = detection(process + "-1", "unknown-2", t + 1000, 2);
        String a3 = detection(process + "-2", "unknown-3", t + 2000, 3);
        String first = people.register(owner, "어머니", List.of(a1, a2, a3)).profileId();
        String b1 = detection(process + "-3", "unknown-4", t + 3000, 4);
        String b2 = detection(process + "-4", "unknown-5", t + 4000, 5);
        String second = people.register(owner, "아버지", List.of(b1, b2)).profileId();
        String c1 = detection(process + "-5", "unknown-6", t + 5000, 6);
        String third = people.register(owner, "이모", List.of(c1)).profileId();
        // 이벤트는 이미 지워졌는데 감지 행만 늦게 들어와 둘째 사람에 붙어 있다
        String late = process + "-6";
        jdbc.sql("insert into deleted_events (event_id, camera_id) values (?, ?)").params(late, camera).update();
        unknownRow(late, "unknown-7", t + 6000, "pending", 7);
        jdbc.sql("update unknowns set profile_id = ? where event_id = ?").params(second, late).update();
        for (String id : List.of(a1, a2, b1, c1)) {
            jdbc.sql("insert into deleted_events (event_id, camera_id) values (?, ?)").params(id, camera).update();
        }
        long v1 = versionOf(first);
        long v3 = versionOf(third);
        published.clear();

        assertThat(deletion.sweep()).isEqualTo(4);

        assertThat(vectorAxes(first)).isEqualTo("3");
        assertThat(vectorAxes(second)).isEqualTo("5");
        assertThat(vectorAxes(third)).as("last detection: stored vector kept").isEqualTo("6");
        assertThat(versionOf(third)).isEqualTo(v3);
        assertThat(versionOf(first)).isGreaterThan(v1);
        assertThat(rebuildOf(first)).isEqualTo(String.valueOf(versionOf(first)));
        assertThat(rebuildOf(second)).isEqualTo(String.valueOf(versionOf(second)));
        assertThat(jdbc.sql("select snapshot_status || '|' || (embedding is null) from unknowns where event_id = ?")
                .param(late).query(String.class).single()).isEqualTo("deleted|true");
        assertThat(published.stream(com.spatialcam.server.profile.ProfileChanged.class)
                .map(e -> e.profileId() + " " + e.kind()).toList())
                .containsExactlyInAnyOrder(first + " DETACHED", second + " DETACHED", third + " SNAPSHOT");
    }

    private String rebuildOf(String profileId) {
        return jdbc.sql("select coalesce(rebuild_version::text, '-') from profiles where profile_id = ?")
                .param(profileId).query(String.class).single();
    }

    private long ownerId() {
        return jdbc.sql("select id from users where username = ?").param(aliceName).query(Long.class).single();
    }

    /** 감지 이벤트 + 감지 행(사진 올라감, Re-ID 벡터 있음) + 사진 오브젝트. */
    private String detection(String id, String localId, long atMs) {
        return detection(id, localId, atMs, 1);
    }

    /** @param axis Re-ID 벡터 = 이 번호 축의 단위 벡터(감지마다 다르게 주면 평균에 누가 들어갔는지 보인다) */
    private String detection(String id, String localId, long atMs, int axis) {
        save(id, UNKNOWN, 5, atMs, null);
        unknownRow(id, localId, atMs, "stored", axis);
        storage.put("snapshots/" + id + ".jpg", FRAME, "image/jpeg");
        return id;
    }

    private void unknownRow(String id, String localId, long atMs, String status) {
        unknownRow(id, localId, atMs, status, 1);
    }

    /** 대표 벡터에서 0 이 아닌 축(쉼표로) — 어느 감지의 벡터가 평균에 들어갔는지. */
    private String vectorAxes(String profileId) {
        return jdbc.sql("""
                        select coalesce(string_agg(i::text, ',' order by i), '') from profiles p,
                               generate_subscripts(p.embedding, 1) i
                        where p.profile_id = ? and p.embedding[i] > 0.01
                        """).param(profileId).query(String.class).single();
    }

    private long versionOf(String profileId) {
        return jdbc.sql("select version from profiles where profile_id = ?").param(profileId).query(Long.class).single();
    }

    private void unknownRow(String id, String localId, long atMs, String status, int axis) {
        jdbc.sql("""
                        insert into unknowns (event_id, camera_id, local_id, detected_at, embedding, snapshot_status, snapshot_key)
                        values (:id, :camera, :local, :at,
                                (select array_agg((case when i = :axis then 1 else 0 end)::real order by i) from generate_series(1, 512) i),
                                :status, case when :status = 'stored' then 'snapshots/' || :id || '.jpg' end)
                        """).param("id", id).param("camera", camera).param("local", localId)
                .param("at", java.time.OffsetDateTime.ofInstant(Instant.ofEpochMilli(atMs), java.time.ZoneOffset.UTC))
                .param("status", status).param("axis", axis).update();
    }

    private List<String> candidateIds(long owner) {
        return people.listCandidates(owner, 200).stream().map(c -> c.eventId()).toList();
    }

    /** 대표 사진: 키 | 고른 감지 | 원형 영역 있음. */
    private String photoOf(String profileId) {
        return jdbc.sql("select snapshot_key || '|' || coalesce(snapshot_event_id, 'null') || '|' || (snapshot_crop_x is not null) "
                        + "from (select coalesce(snapshot_key, 'null') as snapshot_key, snapshot_event_id, snapshot_crop_x "
                        + "from profiles where profile_id = ?) p").param(profileId).query(String.class).single();
    }

    private String profileState(String profileId) {
        return jdbc.sql("select name || '|' || version || '|' || deleted || '|' || md5(embedding::text) || '|' "
                + "|| coalesce(rebuild_version::text, '-') from profiles where profile_id = ?")
                .param(profileId).query(String.class).single();
    }

    private void awaitNoObject(String key) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (storage.read(key).isPresent() && System.nanoTime() < deadline) {
            Thread.sleep(50);
        }
        assertThat(storage.read(key)).as("object %s", key).isEmpty();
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
     * 삭제와 겹친 클립의 첫 수신이 남긴 연결: 수신이 지운 기록을 보기 전에 연결 행을 썼다(대표는 살아 있다). 보정 sweep 이 그 연결만
     * 빼고 클립은 대표에게 그대로 둔다.
     */
    @Test
    void sweepDropsAStaleLinkOfADeletedEventAndKeepsTheClip() {
        String fall = save(process + "-0", FALL, 4, t, null);
        String transit = save(process + "-1", TRANSIT, 4, t + 800, null);
        ClipRecord clip = uploadClip(fall, List.of());
        clips.save(clip);
        assertThat(delete(alice, transit)).isEqualTo(204);
        jdbc.sql("insert into clip_event_links (event_id, clip_event_id, camera_id) values (?, ?, ?)")
                .params(transit, fall, camera).update();   // 겹친 수신이 쓴 연결

        deletion.sweep();
        purger.purge();

        assertThat(count("select count(*) from clip_event_links where clip_event_id = ?", fall)).isZero();
        assertThat(clipOf(fall)).isNotNull();
        assertThat(storage.read(clip.objectKey())).isPresent();
        assertThat(storage.read(clip.keyframeKey())).isPresent();
    }

    /**
     * 검토 12-07 M1: 기기가 지운 기록이 있는 id 로 <b>살아 있는 체류의 episode</b> 를 실은 이벤트를 넣어도(동시에 보낸 두 요청, 또는
     * 삭제 커밋과 겹친 재전송의 결과 상태), 보정은 그 이벤트 하나만 지운다. 기록의 episode 가 그 값으로 바뀌어 살아 있는 체류 전체가
     * 지워지는 일이 없다.
     */
    @Test
    void sweepNeverAdoptsAnEpisodeFromARowTheDeviceSentSoALiveStaySurvives() {
        String deletedEp = process + "-epDel";
        String liveEp = process + "-epLive";
        String gone = save(process + "-0", LOITERING, 3, t, stay(deletedEp, "LOITERING_PHASE_STARTED", t));
        String liveStart = save(process + "-1", LOITERING, 7, t, stay(liveEp, "LOITERING_PHASE_STARTED", t));
        ClipRecord liveClip = uploadClip(liveStart, List.of());
        clips.save(liveClip);
        assertThat(delete(alice, gone)).isEqualTo(204);
        String x = process + "-8";
        jdbc.sql("insert into deleted_events (event_id, camera_id, episode_id, vectors_purged_at) values (?, ?, ?, now())")
                .params(x, camera, deletedEp).update();                              // 수신이 막으며 남긴 기록
        insertRaw(x, LOITERING, stay(liveEp, "LOITERING_PHASE_ENDED", t));         // 같은 id 가 살아 있는 체류의 이벤트로 들어감
        // 사용자가 지운 id 가 삭제 커밋과 겹쳐 다른 episode 로 다시 들어온 경우도 같다
        insertRaw(gone, LOITERING, stay(liveEp, "LOITERING_PHASE_ENDED", t));

        assertThat(deletion.sweep()).isEqualTo(2);
        assertThat(deletion.sweep()).isZero();
        purger.purge();

        assertThat(status(alice, "/api/events/" + liveStart)).as("live stay survives").isEqualTo(200);
        assertThat(clipOf(liveStart)).isNotNull();
        assertThat(storage.read(liveClip.objectKey())).isPresent();
        assertThat(jdbc.sql("select distinct episode_id from deleted_events where camera_id = ?").param(camera)
                .query(String.class).list()).containsExactly(deletedEp);
        // 살아 있는 체류의 종료는 여전히 받는다
        assertThat(events.saveIfAbsent(event(process + "-9", LOITERING, 7, t + 30_000, stay(liveEp, "LOITERING_PHASE_ENDED", t))))
                .isTrue();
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
        segment(run, index, start, end, episodes, 1);
    }

    /** @param segmentEnd 1 = 다음 조각이 이어진다, 2 = run 의 마지막 조각 */
    private void segment(String run, int index, long start, long end, List<String> episodes, int segmentEnd) {
        segmentOf(camera, run, index, start, end, episodes, segmentEnd);
        storage.put(segmentKey(run, index), VIDEO, "video/mp2t");
    }

    private void segmentOf(String cam, String run, int index, long start, long end, List<String> episodes, int segmentEnd) {
        jdbc.sql("""
                        insert into recording_segments (camera_id, run_id, segment_index, start_wall_ms, end_wall_ms,
                                                        segment_end, content_type, init_size, total_bytes, object_key)
                        values (?, ?, ?, ?, ?, ?, 'video/mp2t', 0, 8, ?)
                        """).params(cam, run, index, start, end, segmentEnd, "segments/" + cam + "/" + run + "/" + index + ".ts")
                .update();
        for (String ep : episodes) {
            jdbc.sql("insert into segment_episodes (camera_id, episode_id, run_id, segment_index) values (?, ?, ?, ?)")
                    .params(cam, ep, run, index).update();
        }
    }

    /** 그 run 의 조각을 "받은 지 오래된 것" 으로 만든다(빠른 경로는 방금 받은 조각을 건드리지 않는다). */
    private void age(String run) {
        jdbc.sql("update recording_segments set received_at = now() - interval '10 minutes' where camera_id = ? and run_id = ?")
                .params(camera, run).update();
    }

    private List<Integer> segmentIndexes(String run) {
        return jdbc.sql("select segment_index from recording_segments where camera_id = ? and run_id = ? order by 1")
                .params(camera, run).query(Integer.class).list();
    }

    /** GC 스레드가 끝낼 때까지 기다린다(최대 10 s). */
    private void awaitSegments(String run, List<Integer> expected) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!segmentIndexes(run).equals(expected) && System.nanoTime() < deadline) {
            Thread.sleep(50);
        }
        assertThat(segmentIndexes(run)).as("segments of run %s", run).isEqualTo(expected);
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

    private long unreadCount() {
        return ((Number) http.get().uri("/api/events/unread-count").header(HttpHeaders.AUTHORIZATION, "Bearer " + alice)
                .retrieve().toEntity(Map.class).getBody().get("count")).longValue();
    }

    private static String cookieValue(ResponseEntity<?> res, String name) {
        String c = res.getHeaders().getOrEmpty(HttpHeaders.SET_COOKIE).stream()
                .filter(s -> s.startsWith(name + "=")).findFirst()
                .orElseThrow(() -> new AssertionError("no Set-Cookie " + name));
        int semi = c.indexOf(';');
        return c.substring(name.length() + 1, semi < 0 ? c.length() : semi);
    }

    /** 이름이 name 인 SSE 이벤트의 data 줄. 10 s 안에 안 오면 실패. */
    private static String awaitSignal(BlockingQueue<String> lines, String name) throws InterruptedException {
        String data = pollSignal(lines, name, Duration.ofSeconds(10));
        if (data == null) {
            throw new AssertionError("no SSE event named " + name);
        }
        return data;
    }

    /** 이름이 name 인 SSE 이벤트의 data 줄. within 안에 안 오면 null. */
    private static String pollSignal(BlockingQueue<String> lines, String name, Duration within) throws InterruptedException {
        long deadline = System.nanoTime() + within.toNanos();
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
        return null;
    }
}
