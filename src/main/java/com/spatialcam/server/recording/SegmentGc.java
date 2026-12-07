package com.spatialcam.server.recording;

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

    /** 시험용: 커서를 처음으로. */
    synchronized void resetCursor() {
        cursor = null;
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
        for (String[] run : runs) {
            try {
                removed += sweepRun(run[0], run[1], cutoff);
            } catch (RuntimeException e) {
                log.warn("segment gc: run {} skipped: {}", run[1], e.toString());
            }
        }
        return removed;
    }

    private record Seg(int index, long start, long end, Instant received, String objectKey) {
    }

    int sweepRun(String camera, String run, Instant cutoff) {
        Integer n = tx.execute(status -> {
            segments.lockRun(camera, run);
            return sweepLocked(camera, run, cutoff);
        });
        return n == null ? 0 : n;
    }

    private int sweepLocked(String camera, String run, Instant cutoff) {
        List<Seg> segs = jdbc.sql("""
                        select segment_index, start_wall_ms, end_wall_ms, received_at, object_key
                        from recording_segments where camera_id = :camera and run_id = :run
                        """)
                .param("camera", camera).param("run", run)
                .query((rs, n) -> new Seg(rs.getInt(1), rs.getLong(2), rs.getLong(3), rs.getTimestamp(4).toInstant(),
                        rs.getString(5))).list();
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

        List<Integer> orphans = new ArrayList<>();
        for (Seg s : segs) {
            if (!s.received().isBefore(cutoff)) {
                continue;
            }
            boolean listed = listedOn.getOrDefault(s.index(), Set.of()).stream().anyMatch(alive::containsKey);
            boolean windowed = alive.entrySet().stream().anyMatch(e -> overlaps(s, e.getValue(), lastWritten.get(e.getKey())));
            if (!listed && !windowed) {
                orphans.add(s.index());
            }
        }
        if (orphans.isEmpty()) {
            return 0;
        }
        // 기준 조건을 다시 건다(심층 방어 — 잠금 밖에서 행이 바뀌는 경로가 생겨도 방금 받은 조각은 지우지 않게)
        List<Integer> deleted = jdbc.sql("""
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
