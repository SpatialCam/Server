package com.spatialcam.server.recording;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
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
import com.spatialcam.server.event.EventFeedStore;
import com.spatialcam.server.event.EventRecord;
import com.spatialcam.server.event.EventStore;
import com.spatialcam.server.search.SearchStore;

/**
 * 고아 조각 GC(Proto 79c3240): 24 h 지난 조각 중 연결된 체류(기재 또는 시각 창)의 이벤트가 하나도 없는 것만 지운다. 실제 Postgres·S3.
 * 행은 GC 가, 오브젝트는 커밋 뒤 StoragePurger 가 지운다(V22 삭제 대기열) — 시험은 purge() 를 직접 불러 기다리지 않는다.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.grpc.server.port=0",
        "spatialcam.auth.admin-password=gc-test-admin",
        "spatialcam.auth.jwt-secret=dGVzdC1qd3Qtc2VjcmV0LTAxMjM0NTY3ODlhYmNkZWY=",
        // purger 의 주기 sweep 이 "대기열에 적음 → 행을 되살림" 사이에 끼어들지 않게(검토 12-07) — 테스트가 직접 purge() 를 부른다
        "spatialcam.storage.purge-initial-delay-ms=3600000"
})
@Import({TestcontainersConfiguration.class, com.spatialcam.server.S3TestcontainersConfiguration.class})
@SuppressWarnings("unchecked")
class SegmentGcTests {

    static final String PASSWORD = "quiet-fold-river";
    static final int LOITERING = EventType.EVENT_TYPE_LOITERING.getNumber();
    static final int TRANSIT = EventType.EVENT_TYPE_TRANSIT.getNumber();
    static final int FALL = EventType.EVENT_TYPE_FALL.getNumber();
    static final String SETTLED = "{\"end\":\"TRANSIT_END_SETTLED\"}";
    static final String STARTED = "{\"phase\":\"LOITERING_PHASE_STARTED\",\"episode_id\":\"ep-%s\"}";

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
    com.spatialcam.server.storage.ObjectStorage storage;

    @Autowired
    SegmentGc gc;

    @Autowired
    com.spatialcam.server.storage.StoragePurger purger;

    @Autowired
    com.spatialcam.server.storage.StorageDeletions deletions;

    @Autowired
    org.springframework.transaction.support.TransactionTemplate tx;

    private RestClient http;
    private String alice;
    private String camera;
    private String process;
    private Instant base;

    @BeforeEach
    void setUp() {
        http = RestClient.builder().baseUrl("http://localhost:" + port)
                .defaultStatusHandler(HttpStatusCode::isError, (req, res) -> { }).build();
        String name = "u" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        assertThat(http.post().uri("/api/auth/signup").contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("username", name, "password", PASSWORD, "privacyConsent", true))
                .retrieve().toBodilessEntity().getStatusCode().value()).isEqualTo(201);
        alice = (String) http.post().uri("/api/auth/login").contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("username", name, "password", PASSWORD)).retrieve().toEntity(Map.class).getBody()
                .get("access_token");
        camera = "cam-fold-" + UUID.randomUUID();
        jdbc.sql("""
                        insert into cameras (camera_id, secret_hash, owner_id, claimed_at)
                        values (:camera, '{noop}unused', (select id from users where username = :user), now())
                        """).param("camera", camera).param("user", name).update();
        base = Instant.now().minusSeconds(600).truncatedTo(ChronoUnit.MILLIS);
        process = camera + "-" + base.toEpochMilli();
    }

    @Test
    void onlySegmentsWithoutAnyLinkedStayEventAreRemoved() {
        long t = base.toEpochMilli();
        String ep = process + "-ep1";
        save(process + "-0", LOITERING, 3, Instant.ofEpochMilli(t + 22_000), null,
                "{\"episode_id\":\"" + ep + "\",\"episode_start_wall_ms\":\"" + (t + 25_000) + "\"}");
        save(process + "-1", LOITERING, 3, Instant.ofEpochMilli(t + 38_000), null,
                "{\"phase\":\"LOITERING_PHASE_ENDED\",\"episode_id\":\"" + ep + "\"}");
        String run = process + "-r1";
        segment(camera, run, 0, t, t + 10_000, 1, List.of());               // 창(25−4 = 21 s ~ 40 s) 밖, 기재 없음 → 지움
        segment(camera, run, 1, t + 20_000, t + 30_000, 1, List.of());      // 창 안(PRE 부분), 기재 없음 → 남김
        segment(camera, run, 2, t + 30_000, t + 40_000, 1, List.of(ep));    // 기재 + 창 → 남김
        segment(camera, run, 3, t + 40_000, t + 41_000, 2, List.of(ep));    // 창 끝 뒤 짧은 RUN_END, 기재만 → 남김
        String lonely = process + "-r2";                                     // 이벤트가 끝내 안 온 체류만 적힌 run → 전부 지움
        segment(camera, lonely, 0, t + 60_000, t + 70_000, 2, List.of(process + "-ep9"));
        String fresh = process + "-r3";                                      // 최근 수신 → 아직 지우지 않음
        segment(camera, fresh, 0, t + 80_000, t + 90_000, 1, List.of());
        for (int i = 0; i < 4; i++) {
            storage.put(key(run, i, ".ts"), new byte[] {1}, "video/mp2t");
        }
        storage.put(key(lonely, 0, ".ts"), new byte[] {1}, "video/mp2t");
        storage.put(key(lonely, 0, ".m4s"), new byte[] {1}, "video/mp4");   // 재전송으로 확장자가 바뀐 옛 오브젝트
        storage.put(key(run, 0, ".bin"), new byte[] {1}, "application/octet-stream");
        storage.put(key(fresh, 0, ".ts"), new byte[] {1}, "video/mp2t");
        jdbc.sql("update recording_segments set received_at = now() - interval '25 hours' where run_id in (?, ?)")
                .params(run, lonely).update();

        assertThat(gc.sweep()).isGreaterThanOrEqualTo(2);
        purger.purge();

        assertThat(indexes(run)).containsExactly(1, 2, 3);
        assertThat(indexes(lonely)).isEmpty();
        assertThat(indexes(fresh)).containsExactly(0);
        assertThat(storage.read(key(run, 0, ".ts"))).isEmpty();
        assertThat(storage.read(key(run, 0, ".bin"))).isEmpty();
        assertThat(storage.read(key(run, 1, ".ts"))).isPresent();
        assertThat(storage.read(key(lonely, 0, ".ts"))).isEmpty();
        assertThat(storage.read(key(lonely, 0, ".m4s"))).isEmpty();
        assertThat(storage.read(key(fresh, 0, ".ts"))).isPresent();
        assertThat(jdbc.sql("select count(*) from segment_episodes where run_id = ?").param(lonely).query(Integer.class)
                .single()).isZero();   // cascade
        assertThat(pendingDeletions()).isZero();   // 대기열에 남은 것 없음
    }

    /**
     * 검토 dd29aa3 M1: 계속 보관되는 run 이 한 번에 보는 수보다 많아도 커서로 이어 가서 뒤의 고아에 닿는다(예전에는 같은 앞 run 만
     * 되풀이해 영영 지우지 못했다). 한 번에 2 run 으로 줄여 "200 개 초과"를 재현한다.
     */
    @Test
    void cursorReachesOrphansBehindManyKeptRuns() {
        long t = base.toEpochMilli();
        List<String> kept = List.of(process + "-r1", process + "-r2", process + "-r3", process + "-r4", process + "-r5");
        for (int i = 0; i < kept.size(); i++) {
            String ep = process + "-ep" + i;
            save(process + "-" + i, LOITERING, 3, Instant.ofEpochMilli(t + 1_000), null,
                    "{\"episode_id\":\"" + ep + "\",\"episode_start_wall_ms\":\"" + (t + 2_000) + "\"}");
            segment(camera, kept.get(i), 0, t, t + 10_000, 1, List.of(ep));
        }
        String orphan = process + "-r9";
        segment(camera, orphan, 0, t, t + 10_000, 2, List.of(process + "-gone"));
        storage.put(key(orphan, 0, ".ts"), new byte[] {1}, "video/mp2t");
        jdbc.sql("update recording_segments set received_at = now() - interval '25 hours' where camera_id = ?")
                .param(camera).update();
        gc.resetCursor();
        gc.runsPerTick = 2;
        try {
            int sweeps = 0;
            while (!indexes(orphan).isEmpty() && sweeps++ < 100) {
                gc.sweep();
            }
            purger.purge();
            assertThat(indexes(orphan)).isEmpty();
            assertThat(storage.read(key(orphan, 0, ".ts"))).isEmpty();
            kept.forEach(r -> assertThat(indexes(r)).containsExactly(0));
        } finally {
            gc.runsPerTick = SegmentGc.RUNS_PER_TICK;
            gc.resetCursor();
        }
    }

    /** 검토 864107b: 삭제 대기 key 라도 그사이 재전송으로 행이 다시 생겼으면 지우지 않는다. 행 없는 key 는 지운다. */
    @Test
    void pendingKeysAreDroppedWhenARetransmissionBroughtTheRowBack() {
        long t = base.toEpochMilli();
        String run = process + "-r1";
        segment(camera, run, 0, t, t + 10_000, 1, List.of());   // 방금 받음 → 이번 주기 대상 아님
        storage.put(key(run, 0, ".ts"), new byte[] {1}, "video/mp2t");
        storage.put(key(run, 7, ".ts"), new byte[] {1}, "video/mp2t");   // 행 없음 — 지난번에 지우지 못한 고아
        String lock = com.spatialcam.server.clip.SegmentStore.lockKey(camera, run);
        tx.executeWithoutResult(status -> {
            deletions.enqueueSegment(camera, run, key(run, 0, ".ts"), lock);
            deletions.enqueueSegment(camera, run, key(run, 7, ".ts"), lock);
        });

        gc.sweep();
        purger.purge();

        assertThat(storage.read(key(run, 0, ".ts"))).isPresent();
        assertThat(storage.read(key(run, 7, ".ts"))).isEmpty();
        assertThat(pendingDeletions()).isZero();
    }

    /**
     * 검토 12-07 #1: 행 삭제가 커밋되지 않으면 오브젝트도 지워지지 않는다. 예전에는 트랜잭션 안에서 S3 를 먼저 지워, 커밋이 실패하면
     * 행만 되살아나 재생이 "segment object missing" 이 됐다. 바깥 트랜잭션을 롤백해 "커밋 실패" 를 재현한다.
     */
    @Test
    void objectsSurviveWhenTheRowDeletionDoesNotCommit() {
        long t = base.toEpochMilli();
        String lonely = process + "-r2";   // 이벤트가 없는 체류만 적힌 run — 고아
        segment(camera, lonely, 0, t, t + 10_000, 2, List.of(process + "-ep9"));
        storage.put(key(lonely, 0, ".ts"), new byte[] {1}, "video/mp2t");
        jdbc.sql("update recording_segments set received_at = now() - interval '25 hours' where run_id = ?")
                .param(lonely).update();

        tx.executeWithoutResult(status -> {
            assertThat(gc.sweepRun(camera, lonely, Instant.now().minus(24, ChronoUnit.HOURS))).isEqualTo(1);
            assertThat(indexes(lonely)).isEmpty();          // 이 트랜잭션 안에서는 지워졌다
            assertThat(pendingDeletions()).isPositive();    // 지울 key 가 같은 트랜잭션에 적혔다
            status.setRollbackOnly();
        });
        purger.purge();

        assertThat(indexes(lonely)).containsExactly(0);                    // 행이 되살아났고
        assertThat(storage.read(key(lonely, 0, ".ts"))).isPresent();       // 오브젝트도 그대로
        assertThat(pendingDeletions()).isZero();                           // 적은 것도 같이 롤백

        // 같은 고아를 정상 커밋으로 다시 지우면 행·오브젝트 모두 사라진다
        assertThat(gc.sweepRun(camera, lonely, Instant.now().minus(24, ChronoUnit.HOURS))).isEqualTo(1);
        purger.purge();
        assertThat(indexes(lonely)).isEmpty();
        assertThat(storage.read(key(lonely, 0, ".ts"))).isEmpty();
        assertThat(pendingDeletions()).isZero();
    }

    /** 실제 S3 의 접두어 삭제 + 되살아난 run: 접두어를 적은 뒤 그 run 에 조각이 다시 생겼으면 아무것도 지우지 않는다. 없으면 통째로. */
    @Test
    void runPrefixIsDeletedOnlyWhileTheRunHasNoRows() {
        long t = base.toEpochMilli();
        String revived = process + "-r1";
        String empty = process + "-r2";
        for (String run : List.of(revived, empty)) {
            storage.put(key(run, 0, ".ts"), new byte[] {1}, "video/mp2t");
            storage.put(key(run, 1, ".m4s"), new byte[] {1}, "video/mp4");
            String prefix = "segments/" + camera + "/" + run + "/";
            tx.executeWithoutResult(status -> deletions.enqueueRun(camera, run, prefix,
                    com.spatialcam.server.clip.SegmentStore.lockKey(camera, run)));
        }
        segment(camera, revived, 0, t, t + 10_000, 1, List.of());   // 재전송으로 조각 0 이 다시 왔다

        purger.purge();

        assertThat(storage.read(key(revived, 0, ".ts"))).isPresent();
        assertThat(storage.read(key(revived, 1, ".m4s"))).isPresent();   // 접두어 삭제 자체를 하지 않는다
        assertThat(storage.read(key(empty, 0, ".ts"))).isEmpty();
        assertThat(storage.read(key(empty, 1, ".m4s"))).isEmpty();
        assertThat(pendingDeletions()).isZero();
    }

    /** tick 과 같은 경로: sweep 의 커밋 뒤 purger 가 스스로 깨어나 지운다(시험이 purge() 를 부르지 않는다). */
    @Test
    void committedSweepWakesThePurger() throws InterruptedException {
        long t = base.toEpochMilli();
        String lonely = process + "-r2";
        segment(camera, lonely, 0, t, t + 10_000, 2, List.of(process + "-ep9"));
        storage.put(key(lonely, 0, ".ts"), new byte[] {1}, "video/mp2t");
        jdbc.sql("update recording_segments set received_at = now() - interval '25 hours' where run_id = ?")
                .param(lonely).update();

        assertThat(gc.sweepRun(camera, lonely, Instant.now().minus(24, ChronoUnit.HOURS))).isEqualTo(1);

        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(20);
        while (storage.read(key(lonely, 0, ".ts")).isPresent() && System.nanoTime() < deadline) {
            Thread.sleep(100);
        }
        assertThat(storage.read(key(lonely, 0, ".ts"))).isEmpty();
    }

    /** 이 시험 카메라의 조각 삭제 대기 수(다른 시험이 남긴 행과 섞이지 않게 카메라 접두어로). */
    /**
     * 검토 12-07: 지운 체류만 적혔지만 살아 있는 체류의 창에 걸려 끝내 남는 조각이 있으면 그 run 은 지운 체류 정리의 대상으로 계속
     * 잡힌다. 그런 run 이 한 번에 보는 수만큼 쌓여도 뒤의 run 에 닿아야 한다(커서).
     */
    @Test
    void theDeletedStayPassWalksPastRunsItCanNeverClear() {
        long t = base.toEpochMilli();
        String epA = process + "-epA";
        String epB = process + "-epB";
        jdbc.sql("insert into deleted_events (event_id, camera_id, episode_id) values (?, ?, ?)")
                .params(process + "-0", camera, epA).update();
        save(process + "-2", LOITERING, 7, Instant.ofEpochMilli(t + 7_500), null,
                "{\"phase\":\"LOITERING_PHASE_STARTED\",\"episode_id\":\"" + epB + "\",\"episode_start_wall_ms\":\""
                        + (t + 8_000) + "\"}");
        String stuck = process + "-r1";                                      // 조각 0 은 지운 체류만 적혔지만 B 의 앞부분 → 끝내 남는다
        segment(camera, stuck, 0, t, t + 10_000, 1, List.of(epA));
        segment(camera, stuck, 1, t + 10_000, t + 20_000, 2, List.of(epB));
        String clear = process + "-r2";
        segment(camera, clear, 0, t + 100_000, t + 110_000, 2, List.of(epA));
        jdbc.sql("update recording_segments set received_at = now() - interval '10 minutes' where camera_id = ?")
                .param(camera).update();
        int candidates = jdbc.sql("""
                        select count(*) from (select distinct se.camera_id, se.run_id from segment_episodes se
                        join deleted_events d on d.camera_id = se.camera_id and d.episode_id = se.episode_id) x
                        """).query(Integer.class).single();

        gc.runsPerTick = 1;
        gc.resetCursor();
        try {
            for (int i = 0; i < candidates + 1 && !indexes(clear).isEmpty(); i++) {
                gc.sweepDeleted(null);
            }
        } finally {
            gc.runsPerTick = SegmentGc.RUNS_PER_TICK;
            gc.resetCursor();
        }

        assertThat(indexes(clear)).as("reached although an earlier run stays a candidate forever").isEmpty();
        assertThat(indexes(stuck)).containsExactly(0, 1);
    }

    private int pendingDeletions() {
        return jdbc.sql("select count(*) from storage_deletions where starts_with(object_key, ?)")
                .param("segments/" + camera + "/").query(Integer.class).single();
    }

    private String key(String run, int index, String ext) {
        return "segments/" + camera + "/" + run + "/" + index + ext;
    }

    private List<Integer> indexes(String run) {
        return jdbc.sql("select segment_index from recording_segments where run_id = ? order by 1").param(run)
                .query(Integer.class).list();
    }

    private void segment(String cam, String run, int index, long start, long end, int segmentEnd, List<String> episodes) {
        jdbc.sql("""
                        insert into recording_segments (camera_id, run_id, segment_index, start_wall_ms, end_wall_ms,
                                                        segment_end, content_type, total_bytes, object_key)
                        values (?, ?, ?, ?, ?, ?, 'video/mp2t', 1000, ?)
                        """).params(cam, run, index, start, end, segmentEnd, "segments/" + cam + "/" + run + "/" + index + ".ts")
                .update();
        for (String ep : episodes) {
            jdbc.sql("insert into segment_episodes (camera_id, episode_id, run_id, segment_index) values (?, ?, ?, ?)")
                    .params(cam, ep, run, index).update();
        }
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> item(String eventId) {
        return feed("").stream().filter(e -> eventId.equals(e.get("eventId"))).findFirst().orElseThrow();
    }

    private String save(String id, int type, int track, Instant at, Instant judged, String payload) {
        assertThat(events.saveIfAbsent(new EventRecord(id, camera, type, track, 0, null, null, null, null, null,
                false, payload, at, new byte[] {1}, List.of(), List.of(), judged == null ? null : judged.toEpochMilli())))
                .isTrue();
        return id;
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> feed(String query) {
        ResponseEntity<List> res = http.get().uri("/api/events" + query)
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + alice).retrieve().toEntity(List.class);
        assertThat(res.getStatusCode().value()).as("feed %s", res.getBody()).isEqualTo(200);
        return res.getBody();
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> one(String eventId) {
        ResponseEntity<Map> res = http.get().uri("/api/events/" + eventId)
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + alice).retrieve().toEntity(Map.class);
        assertThat(res.getStatusCode().value()).as("event %s", res.getBody()).isEqualTo(200);
        return res.getBody();
    }

    private long unreadCount() {
        return ((Number) http.get().uri("/api/events/unread-count").header(HttpHeaders.AUTHORIZATION, "Bearer " + alice)
                .retrieve().toEntity(Map.class).getBody().get("count")).longValue();
    }

    private static List<Object> ids(List<Map<String, Object>> feed) {
        return feed.stream().map(e -> e.get("eventId")).toList();
    }
}
