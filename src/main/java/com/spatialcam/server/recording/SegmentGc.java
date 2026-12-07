package com.spatialcam.server.recording;

import org.springframework.transaction.event.TransactionalEventListener;
import org.springframework.transaction.event.TransactionPhase;
import java.time.Duration;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;

import jakarta.annotation.PreDestroy;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.spatialcam.server.recording.RecordingStore.EpisodeTimes;
import com.spatialcam.server.clip.SegmentStore;
import com.spatialcam.server.storage.StorageDeletions;
import com.spatialcam.server.storage.StoragePurger;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * 고아 조각 정리(Proto 79c3240 보관 규칙): 수신 후 orphan-after(기본 24 h)가 지났고, 연결된 체류의 이벤트(STARTED·ENDED)가
 * 하나도 남아 있지 않은 조각을 지운다. 연결 = episode_ids 에 적힘 <b>또는</b> 시각 창(재생과 같은 창)으로 이어짐 — 둘 중 하나면 된다:
 * 체류 끝 뒤의 짧은 RUN_END 조각은 기재로만, 체류 앞부분(PRE) 조각은 창으로만 이어진다.
 *
 * <ul>
 *   <li>사람 삭제는 이벤트를 지우지 않으므로 조각도 남는다(이름만 빠짐 — 사용자 결정 12-04).</li>
 *   <li>ENDED 만 있고 episode_start_wall_ms 가 0 이면 창이 없어(시작을 모름) 기재되지 않은 PRE 조각은 지워진다 — 재생도 그 조각을
 *       잇지 않으므로 같다.</li>
 *   <li>run 단위로 수신과 같은 잠금({@link SegmentStore#lockRun}) 안에서 판정 → 행 삭제(received_at &lt; 기준 조건을 다시 걸고
 *       returning) → 반환된 index 의 오브젝트 key 를 <b>삭제 대기열에 적는다</b>({@link StorageDeletions}, 같은 트랜잭션). run 의
 *       행이 0 개로 확인되면 segments/&lt;camera&gt;/&lt;run&gt;/ 접두어도 적는다(확장자가 바뀐 옛 오브젝트까지).</li>
 *   <li>오브젝트는 여기서 지우지 않는다 — 커밋 뒤 {@link StoragePurger} 가 지운다(검토 12-07 #1: 예전에는 커밋 전에 S3 를 지워,
 *       커밋이 실패하면 행만 되살아나 재생이 "segment object missing" 이 됐고, 그동안 DB 커넥션·run 잠금도 잡고 있었다).
 *       실패한 삭제는 대기열에 남아 다시 시도된다(재기동해도 — 예전의 메모리 목록은 재기동하면 잊었다). 지우기 직전 그 key 의 조각
 *       행이 다시 생겼는지 run 잠금 안에서 확인한다(재전송, 검토 864107b 와 같은 규칙).</li>
 *   <li>한 번에 최대 runsPerTick run, (camera_id, run_id) keyset 커서로 이어서 — 체류 이벤트가 남아 계속 보관되는 run 이 많아도
 *       뒤의 고아에 닿는다. 끝까지 가면 처음으로.</li>
 *   <li>전용 스레드에서 돈다(run 이 많을 때 다른 @Scheduled 작업을 늦추지 않게). 주기 트리거만 기본 스케줄러가 건다.</li>
 * </ul>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class SegmentGc {

    static final int RUNS_PER_TICK = 200;
    private static final List<String> EXTENSIONS = List.of(".ts", ".m4s", ".bin");

    private final JdbcClient jdbc;
    private final RecordingStore store;
    private final SegmentStore segments;
    private final StorageDeletions deletions;
    private final StoragePurger purger;
    private final SegmentProperties props;
    private final TransactionTemplate tx;
    /** 시험이 기준 시각·한 번에 볼 run 수를 바꿀 수 있게. */
    Clock clock = Clock.systemUTC();
    int runsPerTick = RUNS_PER_TICK;

    /** 다음에 이어 볼 위치(마지막으로 본 run). null = 처음부터. */
    private String[] cursor;
    /** 지운 체류 조각 정리({@link #sweepDeleted})의 주기 실행이 이어 볼 위치. */
    private String[] deletedCursor;

    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "segment-gc");
        t.setDaemon(true);
        return t;
    });
    private final AtomicBoolean running = new AtomicBoolean();

    @PreDestroy
    void stop() {
        worker.shutdownNow();
    }

    @Scheduled(initialDelayString = "${spatialcam.segments.gc-initial-delay-ms:120000}",
            fixedDelayString = "${spatialcam.segments.gc-interval-ms:600000}")
    public void tick() {
        if (!running.compareAndSet(false, true)) {
            return;   // 앞 주기가 아직 도는 중
        }
        try {
            worker.execute(() -> {
                try {
                    int removed = sweep();
                    if (removed > 0) {
                        log.info("segment gc: removed {} orphan segment(s)", removed);
                    }
                } catch (RuntimeException e) {
                    log.warn("segment gc failed: {}", e.toString());
                } finally {
                    running.set(false);
                }
            });
        } catch (RejectedExecutionException e) {
            running.set(false);   // 종료 중
        }
    }

    /** 빠른 경로는 받은 지 이만큼 지난 조각만 본다(서버 수신 시각 기준 — 엣지 시각이 아니다). */
    static final Duration DELETED_GRACE = Duration.ofSeconds(60);

    /** 이벤트 삭제가 커밋되면 그 카메라의 "지운 체류만 쓰던 조각" 을 바로 지운다(GC 스레드에서). */
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void on(com.spatialcam.server.event.EventsDeleted e) {
        try {
            worker.execute(() -> {
                try {
                    int removed = sweepDeletedOf(e.cameraId(), e.eventIds());
                    if (removed > 0) {
                        log.info("segment gc: removed {} segment(s) used only by deleted stays", removed);
                    }
                } catch (RuntimeException ex) {
                    log.warn("segment gc after a deletion failed: {}", ex.toString());   // 다음 주기가 다시 한다
                }
            });
        } catch (RejectedExecutionException ex) {
            // 종료 중 — 다음 기동의 주기가 한다
        }
    }

    /**
     * 지운 체류만 쓰던 조각을 보존 기간(24 h)을 기다리지 않고 지운다(사용자 결정 12-07). 다른 체류의 영상을 지우지 않는 것이
     * 먼저다 — 아래를 <b>전부</b> 만족하는 조각만 지우고, 하나라도 못 맞추면 지금처럼 보존 기간 뒤 주기 GC 가 판정한다.
     * <ol>
     *   <li>그 조각을 적은 체류(segment_episodes)가 하나 이상이고 <b>전부</b> 지운 체류다(V23 deleted_events.episode_id).</li>
     *   <li><b>뒤따르는 조각이 와 있다</b>: 같은 run 에서 이 조각 끝 + {@link #leadInMs()} 까지를 덮는 다음 조각들이 빠짐없이 도착했거나,
     *       그 전에 run 이 끝났다(RUN_END·INTERRUPTED 로 닫힌 조각). run 도중 시작된 체류는 판정된 뒤의 조각에만 적히므로
     *       (proto ClipHeader.episode_ids: "체류 시작 − PRE ~ 판정" 이 담긴 이전 조각에는 적히지 않는다), 뒤 조각이 오기 전에는
     *       이 조각을 앞부분으로 쓰는 체류가 있는지 알 수 없다. 엣지가 끊겼다가 밀린 조각을 순서대로 올릴 때가 그렇다.</li>
     *   <li><b>그 뒤 조각들에 모르는 체류가 없다</b>: 적힌 체류가 전부 지운 체류이거나 이벤트가 저장된 체류다. 이벤트가 아직 오지 않은
     *       (그리고 지운 기록도 없는) 체류가 하나라도 적혀 있으면 남긴다 — 그 체류의 시작이 어디인지 모른다.</li>
     *   <li>이벤트가 남은 어느 체류의 재생 창(시작 − PRE − 1 s ~ 끝)에도 걸리지 않는다 — 주기 GC 와 같은 판정.</li>
     *   <li>받은 지 {@link #DELETED_GRACE} 가 지났다(서버 수신 시각).</li>
     * </ol>
     * 지운 체류의 "적힘" 행은, 다른(지워지지 않은) 체류가 같이 적어 이 경로로는 지워질 수 없는 조각의 것만 지운다(그런 run 을 매번
     * 다시 보지 않게). 조건을 아직 못 맞춘 조각의 행은 남겨 다음 주기에 다시 판정한다 — 그중에는 끝내 못 지우는 것도 있다(지운 체류만
     * 적혔지만 살아 있는 체류의 창에 걸린 조각). 그런 run 이 쌓여도 뒤의 run 에 닿도록, 모든 카메라를 보는 주기 실행은 한 번에
     * runsPerTick run 씩 (camera_id, run_id) 커서로 이어서 본다(검토 12-07, {@link #sweep()} 와 같은 방식). 끝까지 가면 처음으로.
     * 삭제 직후의 실행({@link #on})은 방금 지운 이벤트의 체류가 적힌 run 만 바로 본다.
     *
     * @param camera null 이면 모든 카메라(주기 실행 — 커서로 한 쪽씩). 카메라를 주면 그 카메라의 해당 run 전부
     * @return 지운 조각(행) 수
     */
    public synchronized int sweepDeleted(String camera) {
        if (camera == null) {
            List<String[]> runs = deletedRuns(null, deletedCursor == null ? new String[] {"", ""} : deletedCursor);
            deletedCursor = runs.size() < runsPerTick ? null : runs.get(runs.size() - 1);
            return sweepDeletedRuns(runs);
        }
        int removed = 0;
        String[] from = {"", ""};
        while (true) {
            List<String[]> runs = deletedRuns(camera, from);
            removed += sweepDeletedRuns(runs);
            if (runs.size() < runsPerTick) {
                return removed;
            }
            from = runs.get(runs.size() - 1);
        }
    }

    /** 방금 지운 이벤트(의 체류)가 적힌 run 만. 여기서 넘친 것·아직 조건을 못 맞춘 것은 주기 실행이 본다. */
    synchronized int sweepDeletedOf(String camera, List<String> eventIds) {
        if (eventIds.isEmpty()) {
            return 0;
        }
        return sweepDeletedRuns(jdbc.sql("""
                        select distinct se.camera_id, se.run_id from segment_episodes se
                        join deleted_events d on d.camera_id = se.camera_id and d.episode_id = se.episode_id
                        where se.camera_id = :camera and d.event_id in (:ids)
                        order by 1, 2 limit :limit
                        """)
                .param("camera", camera).param("ids", eventIds).param("limit", runsPerTick)
                .query((rs, n) -> new String[] {rs.getString(1), rs.getString(2)}).list());
    }

    /** 지운 체류가 적힌 run, (camera_id, run_id) 순으로 from 다음부터 runsPerTick 개. */
    private List<String[]> deletedRuns(String camera, String[] from) {
        return jdbc.sql("""
                        select distinct se.camera_id, se.run_id from segment_episodes se
                        join deleted_events d on d.camera_id = se.camera_id and d.episode_id = se.episode_id
                        where (cast(:camera as text) is null or se.camera_id = :camera) and (se.camera_id, se.run_id) > (:c, :r)
                        order by 1, 2 limit :limit
                        """)
                .param("camera", camera, java.sql.Types.VARCHAR).param("c", from[0]).param("r", from[1])
                .param("limit", runsPerTick)
                .query((rs, n) -> new String[] {rs.getString(1), rs.getString(2)}).list();
    }

    private int sweepDeletedRuns(List<String[]> runs) {
        int removed = 0;
        for (String[] run : runs) {
            try {
                Integer n = tx.execute(status -> {
                    segments.lockRun(run[0], run[1]);
                    return sweepLocked(run[0], run[1], null);
                });
                removed += n == null ? 0 : n;
            } catch (RuntimeException e) {
                log.warn("segment gc: run {} skipped: {}", run[1], e.toString());
            }
        }
        return removed;
    }

    /** 시험용: 커서를 처음으로. */
    synchronized void resetCursor() {
        cursor = null;
        deletedCursor = null;
    }

    /** 한 주기: 다음 runsPerTick run. 오브젝트는 커밋 뒤 {@link StoragePurger} 가 지운다. @return 지운 조각(행) 수 */
    public synchronized int sweep() {
        Instant cutoff = clock.instant().minus(props.orphanAfter());
        String[] from = cursor == null ? new String[] {"", ""} : cursor;
        List<String[]> runs = jdbc.sql("""
                        select camera_id, run_id from recording_segments
                        where received_at < :cutoff and (camera_id, run_id) > (:c, :r)
                        group by camera_id, run_id order by camera_id, run_id limit :limit
                        """)
                .param("cutoff", OffsetDateTime.ofInstant(cutoff, ZoneOffset.UTC)).param("c", from[0]).param("r", from[1])
                .param("limit", runsPerTick)
                .query((rs, n) -> new String[] {rs.getString(1), rs.getString(2)}).list();
        cursor = runs.size() < runsPerTick ? null : runs.get(runs.size() - 1);
        int removed = 0;
        try {
            removed += sweepDeleted(null);   // 삭제 직후 실행이 놓친 것(재시작, 그때는 너무 새 조각)
        } catch (RuntimeException e) {
            log.warn("segment gc: deleted-stay pass skipped: {}", e.toString());
        }
        for (String[] run : runs) {
            try {
                removed += sweepRun(run[0], run[1], cutoff);
            } catch (RuntimeException e) {
                log.warn("segment gc: run {} skipped: {}", run[1], e.toString());
            }
        }
        return removed;
    }

    private record Seg(int index, long start, long end, Instant received, String objectKey, int segmentEnd) {

        /** run 의 마지막 조각(RUN_END = 2, INTERRUPTED = 3). */
        boolean closesRun() {
            return segmentEnd == 2 || segmentEnd == 3;
        }
    }

    /**
     * 빠른 경로의 "뒤따르는 조각" 범위 = {@code spatialcam.segments.lead-in}. 체류가 시작해서 조각에 처음 적히기까지의 길이보다 커야
     * 한다 — 근거와 엣지 설정과의 관계는 {@link SegmentProperties} 의 leadIn 설명.
     */
    long leadInMs() {
        return props.leadIn().toMillis();
    }

    /**
     * 빠른 경로 조건 2·3: 이 조각 뒤 {@link #leadInMs()} 구간의 조각이 빠짐없이 와 있고(또는 run 이 닫혔고), 거기 적힌 체류가 전부
     * 지운 체류이거나 이벤트가 있는 체류인가.
     */
    private boolean followUpKnown(Seg s, Map<Integer, Seg> byIndex, Map<Integer, Set<String>> listedOn,
                                  Set<String> goneStays, Map<String, EpisodeTimes> alive) {
        if (s.closesRun()) {
            return true;
        }
        long need = s.end() + leadInMs();
        for (int i = s.index() + 1; ; i++) {
            Seg next = byIndex.get(i);
            if (next == null) {
                return false;   // 다음 조각이 아직 오지 않았다
            }
            for (String stay : listedOn.getOrDefault(i, Set.of())) {
                if (!goneStays.contains(stay) && !alive.containsKey(stay)) {
                    return false;   // 이벤트가 아직 오지 않은 체류 — 이 조각을 앞부분으로 쓸 수 있다
                }
            }
            if (next.closesRun() || next.end() >= need) {
                return true;
            }
        }
    }

    int sweepRun(String camera, String run, Instant cutoff) {
        Integer n = tx.execute(status -> {
            segments.lockRun(camera, run);
            return sweepLocked(camera, run, cutoff);
        });
        return n == null ? 0 : n;
    }

    /** @param cutoff 보존 기간 기준(주기 GC). null = 지운 체류만 쓰던 조각만 본다({@link #sweepDeleted}). */
    private int sweepLocked(String camera, String run, Instant cutoff) {
        List<Seg> segs = jdbc.sql("""
                        select segment_index, start_wall_ms, end_wall_ms, received_at, object_key, segment_end
                        from recording_segments where camera_id = :camera and run_id = :run
                        """)
                .param("camera", camera).param("run", run)
                .query((rs, n) -> new Seg(rs.getInt(1), rs.getLong(2), rs.getLong(3), rs.getTimestamp(4).toInstant(),
                        rs.getString(5), rs.getInt(6))).list();
        Map<Integer, Set<String>> listedOn = new HashMap<>();
        Map<String, Long> lastWritten = new HashMap<>();
        Map<Integer, Seg> byIndex = new HashMap<>();
        segs.forEach(s -> byIndex.put(s.index(), s));
        jdbc.sql("select episode_id, segment_index from segment_episodes where camera_id = :camera and run_id = :run")
                .param("camera", camera).param("run", run)
                .query(rs -> {
                    String ep = rs.getString(1);
                    Seg s = byIndex.get(rs.getInt(2));
                    listedOn.computeIfAbsent(rs.getInt(2), k -> new HashSet<>()).add(ep);
                    if (s != null) {
                        lastWritten.merge(ep, s.end(), Math::max);
                    }
                });
        Map<String, EpisodeTimes> alive = store.times(camera, lastWritten.keySet());   // 이벤트가 남은 체류

        Set<String> goneStays = Set.of();
        Instant graceCut = null;
        if (cutoff == null) {
            Set<String> listedStays = new HashSet<>();
            listedOn.values().forEach(listedStays::addAll);
            if (listedStays.isEmpty()) {
                return 0;
            }
            goneStays = new HashSet<>(jdbc.sql("""
                            select distinct episode_id from deleted_events
                            where camera_id = :camera and episode_id in (:episodes)
                            """)
                    .param("camera", camera).param("episodes", listedStays).query(String.class).list());
            graceCut = clock.instant().minus(DELETED_GRACE);
        }

        List<Integer> orphans = new ArrayList<>();
        for (Seg s : segs) {
            if (cutoff != null) {
                if (!s.received().isBefore(cutoff)) {
                    continue;
                }
            } else {
                Set<String> on = listedOn.getOrDefault(s.index(), Set.of());
                if (on.isEmpty() || !goneStays.containsAll(on) || !s.received().isBefore(graceCut)
                        || !followUpKnown(s, byIndex, listedOn, goneStays, alive)) {
                    continue;   // sweepDeleted 설명의 조건 1·2·3·5 — 하나라도 못 맞추면 손대지 않는다
                }
            }
            boolean listed = listedOn.getOrDefault(s.index(), Set.of()).stream().anyMatch(alive::containsKey);
            boolean windowed = alive.entrySet().stream().anyMatch(e -> overlaps(s, e.getValue(), lastWritten.get(e.getKey())));
            if (!listed && !windowed) {
                orphans.add(s.index());
            }
        }
        if (cutoff == null && !goneStays.isEmpty()) {
            // 지운 체류의 "적힘" 행은 재생에 쓰이지 않는다(재생은 이벤트에서 출발한다). 지워지지 않은 체류가 같이 적은 조각의 것만
            // 지운다 — 그 조각은 이 경로로 지워질 수 없고, 남겨 두면 이 run 을 매번 다시 본다. 조건을 아직 못 맞춘 조각
            // (지운 체류만 적힘)의 행은 남겨야 다음 주기에 다시 판정된다.
            Set<String> gone = goneStays;
            List<Integer> shared = listedOn.entrySet().stream().filter(e -> !gone.containsAll(e.getValue()))
                    .map(Map.Entry::getKey).toList();
            if (!shared.isEmpty()) {
                jdbc.sql("""
                                delete from segment_episodes
                                where camera_id = :camera and run_id = :run and episode_id in (:gone) and segment_index in (:idx)
                                """)
                        .param("camera", camera).param("run", run).param("gone", goneStays).param("idx", shared).update();
            }
        }
        if (orphans.isEmpty()) {
            return 0;
        }
        // 기준 조건을 다시 건다(심층 방어 — 잠금 밖에서 행이 바뀌는 경로가 생겨도 방금 받은 조각은 지우지 않게)
        List<Integer> deleted = cutoff == null
                ? jdbc.sql("""
                                delete from recording_segments
                                where camera_id = :camera and run_id = :run and segment_index in (:idx) and received_at < :grace
                                returning segment_index
                                """)
                        .param("camera", camera).param("run", run).param("idx", orphans)
                        .param("grace", OffsetDateTime.ofInstant(graceCut, ZoneOffset.UTC))
                        .query(Integer.class).list()
                : jdbc.sql("""
                        delete from recording_segments
                        where camera_id = :camera and run_id = :run and segment_index in (:idx) and received_at < :cutoff
                        returning segment_index
                        """)
                .param("camera", camera).param("run", run).param("idx", orphans)
                .param("cutoff", OffsetDateTime.ofInstant(cutoff, ZoneOffset.UTC)).query(Integer.class).list();
        if (deleted.isEmpty()) {
            return 0;
        }
        // 오브젝트는 여기서 지우지 않는다 — 지울 key 를 같은 트랜잭션에 적고, 커밋 뒤 purger 가 지운다(롤백되면 적은 것도 사라진다)
        String prefix = "segments/" + camera.replace('/', '_') + "/" + run + "/";
        String lock = SegmentStore.lockKey(camera, run);
        Set<String> keys = new java.util.LinkedHashSet<>();
        for (int i : deleted) {
            Seg s = byIndex.get(i);
            if (s != null) {
                keys.add(s.objectKey());
            }
            EXTENSIONS.forEach(ext -> keys.add(prefix + i + ext));   // 재전송으로 확장자가 바뀐 옛 오브젝트
        }
        boolean runEmpty = jdbc.sql("select not exists (select 1 from recording_segments where camera_id = :camera and run_id = :run)")
                .param("camera", camera).param("run", run).query(Boolean.class).single();
        if (runEmpty) {
            // run 전체(확장자가 바뀐 옛 오브젝트까지). key 들보다 먼저 적는다 → 먼저 처리되고, 그때 아래 key 할 일도 같이 끝난다
            deletions.enqueueRun(camera, run, prefix, lock);
        }
        // run 이 비어도 key 별로 적어 둔다: 접두어를 처리하기 전에 재전송으로 run 이 되살아나면 접두어는 버려지고 key 별로 확인된다
        keys.forEach(key -> deletions.enqueueSegment(camera, run, key, lock));
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    purger.kick();
                }
            });
        }
        return deleted.size();
    }

    /** 재생과 같은 창(시작 − PRE − 1 s ~ min(ENDED + POST, 그 run 에서 적힌 마지막 끝)). 시작을 모르면 창으로는 잇지 않는다. */
    private boolean overlaps(Seg s, EpisodeTimes t, long lastWrittenEnd) {
        Long start = t.episodeStartMs() != null && t.episodeStartMs() > 0 ? t.episodeStartMs()
                : t.startedMs() != null ? Long.valueOf(t.startedMs() + 500) : null;
        if (start == null) {
            return false;
        }
        long windowStart = start - Playback.linkMarginMs(props);
        long end = t.endedMs() == null ? lastWrittenEnd : Math.min(t.endedMs() + props.postMs(), lastWrittenEnd);
        return s.start() < end && s.end() > windowStart;
    }
}
