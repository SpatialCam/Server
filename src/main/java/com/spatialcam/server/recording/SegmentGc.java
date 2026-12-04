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

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import com.spatialcam.server.recording.RecordingStore.EpisodeTimes;
import com.spatialcam.server.storage.ObjectStorage;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * 고아 조각 정리(Proto 79c3240 보관 규칙): 수신 후 orphan-after(기본 24 h)가 지났고, 연결된 체류의 이벤트(STARTED·ENDED)가
 * 하나도 남아 있지 않은 조각을 지운다. 연결 = episode_ids 에 적힘 <b>또는</b> 시각 창(재생과 같은 창)으로 이어짐 — 둘 중 하나면 된다:
 * 체류 끝 뒤의 짧은 RUN_END 조각은 기재로만, 체류 앞부분(PRE) 조각은 창으로만 이어진다.
 *
 * <ul>
 *   <li>사람 삭제는 이벤트를 지우지 않으므로 조각도 남는다(이름만 빠짐 — 사용자 결정 12-04).</li>
 *   <li>순서: 행 → 오브젝트("행이 있으면 오브젝트도 있다" 유지). 오브젝트 삭제가 실패하면 고아 오브젝트만 남고, run 의 마지막
 *       조각이 지워질 때 segments/&lt;camera&gt;/&lt;run&gt;/ 접두어 전체를 지워 함께 정리한다(재전송으로 확장자가 바뀐 옛 오브젝트도).</li>
 *   <li>한 번에 최대 {@value #RUNS_PER_TICK} run. 실패한 run 은 다음 주기에 다시.</li>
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
    private final ObjectStorage storage;
    private final SegmentProperties props;
    /** 시험이 기준 시각을 옮길 수 있게. */
    Clock clock = Clock.systemUTC();

    @Scheduled(initialDelayString = "${spatialcam.segments.gc-initial-delay-ms:120000}",
            fixedDelayString = "${spatialcam.segments.gc-interval-ms:600000}")
    public void tick() {
        try {
            int removed = sweep();
            if (removed > 0) {
                log.info("segment gc: removed {} orphan segment(s)", removed);
            }
        } catch (RuntimeException e) {
            log.warn("segment gc failed: {}", e.toString());
        }
    }

    /** @return 지운 조각 수 */
    public int sweep() {
        OffsetDateTime cutoff = OffsetDateTime.ofInstant(clock.instant().minus(props.orphanAfter()), ZoneOffset.UTC);
        List<String[]> runs = jdbc.sql("""
                        select camera_id, run_id from recording_segments where received_at < :cutoff
                        group by camera_id, run_id limit :limit
                        """)
                .param("cutoff", cutoff).param("limit", RUNS_PER_TICK)
                .query((rs, n) -> new String[] {rs.getString(1), rs.getString(2)}).list();
        int removed = 0;
        for (String[] run : runs) {
            try {
                removed += sweepRun(run[0], run[1], cutoff.toInstant());
            } catch (RuntimeException e) {
                log.warn("segment gc: run {} skipped: {}", run[1], e.toString());
            }
        }
        return removed;
    }

    private record Seg(int index, long start, long end, Instant received, String objectKey) {
    }

    int sweepRun(String camera, String run, Instant cutoff) {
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

        List<Seg> orphans = new ArrayList<>();
        for (Seg s : segs) {
            if (!s.received().isBefore(cutoff)) {
                continue;
            }
            boolean listed = listedOn.getOrDefault(s.index(), Set.of()).stream().anyMatch(alive::containsKey);
            boolean windowed = alive.entrySet().stream().anyMatch(e -> overlaps(s, e.getValue(), lastWritten.get(e.getKey())));
            if (!listed && !windowed) {
                orphans.add(s);
            }
        }
        if (orphans.isEmpty()) {
            return 0;
        }
        jdbc.sql("delete from recording_segments where camera_id = :camera and run_id = :run and segment_index in (:idx)")
                .param("camera", camera).param("run", run).param("idx", orphans.stream().map(Seg::index).toList()).update();
        String prefix = "segments/" + camera.replace('/', '_') + "/" + run + "/";
        if (orphans.size() == segs.size()) {
            storage.deletePrefix(prefix);   // run 전체 — 확장자가 바뀐 옛 오브젝트까지
        } else {
            for (Seg s : orphans) {
                storage.delete(s.objectKey());
                for (String ext : EXTENSIONS) {
                    String key = prefix + s.index() + ext;
                    if (!key.equals(s.objectKey())) {
                        storage.delete(key);
                    }
                }
            }
        }
        return orphans.size();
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
