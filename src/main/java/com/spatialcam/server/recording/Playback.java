package com.spatialcam.server.recording;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.spatialcam.server.recording.RecordingStore.Raw;
import com.spatialcam.server.recording.RecordingStore.Segment;

/**
 * 체류 하나의 재생 목록(읽을 때 계산 — Proto 85ac1eb episode_ids 주석의 연결 규칙).
 *
 * <ul>
 *   <li>창 시작 = episode_start_wall_ms(0·없음이면 STARTED 발생 + 0.5 s) − PRE − 1 s. 체류 이벤트가 하나도 없으면 시작 제한 없음.</li>
 *   <li>그 episode 가 적힌 run 마다 끝 = min(ENDED + POST, 그 run 에서 적힌 마지막 조각 끝), ENDED 가 없으면 뒤쪽.</li>
 *   <li>그 run 안에서 [시작, 끝] 과 겹치는 조각(적히지 않은 앞 조각 포함). 다른 run 은 시각이 겹쳐도 넣지 않는다.</li>
 *   <li>재생 가능한 형식(TS·fMP4)만. run 순서 = 첫 조각 시작 순. run 사이와 index 가 빠진 곳에 discontinuity.</li>
 *   <li>live = 넣은 run 중 하나라도 아직 안 끝남(RUN_END·INTERRUPTED 조각 없음 + 마지막 수신이 runIdle 안).</li>
 *   <li>inSec/outSec = 재생 목록 시간축(조각 길이의 합)에서 창의 시작·끝. live 면 outSec null.</li>
 * </ul>
 *
 * @param items 재생 순서의 조각과 그 앞의 끊김 여부
 */
public record Playback(String episodeId, List<Item> items, boolean live, double inSec, Double outSec) {

    public static final Set<String> PLAYABLE = Set.of("video/mp2t", "video/mp4");

    public record Item(Segment segment, boolean discontinuity) {
        public double durationSec() {
            return (segment.endMs() - segment.startMs()) / 1000.0;
        }
    }

    /** @return 재생할 조각이 없으면 null */
    static Playback of(String episodeId, Raw raw, SegmentProperties props, Instant now) {
        RecordingStore.EpisodeTimes t = raw.times();
        Long start = t.episodeStartMs() != null && t.episodeStartMs() > 0 ? t.episodeStartMs()
                : t.startedMs() != null ? Long.valueOf(t.startedMs() + 500) : null;
        long windowStart = start == null ? Long.MIN_VALUE : start - props.preMs() - 1000;

        List<Map.Entry<String, List<Segment>>> runs = new ArrayList<>(raw.runs().entrySet());
        runs.sort(Comparator.comparingLong(e -> e.getValue().stream().mapToLong(Segment::startMs).min().orElse(0)));

        List<Item> items = new ArrayList<>();
        boolean live = false;
        long lastEnd = Long.MIN_VALUE;   // 마지막으로 넣은 run 의 창 끝
        for (Map.Entry<String, List<Segment>> run : runs) {
            long written = raw.lastWrittenEndByRun().get(run.getKey());
            long end = t.endedMs() == null ? written : Math.min(t.endedMs() + props.postMs(), written);
            List<Segment> chosen = run.getValue().stream()
                    .filter(s -> PLAYABLE.contains(s.contentType()))
                    .filter(s -> s.startMs() < end && s.endMs() > windowStart)
                    .sorted(Comparator.comparingInt(Segment::index))
                    .toList();
            if (chosen.isEmpty()) {
                continue;
            }
            for (int i = 0; i < chosen.size(); i++) {
                boolean gap = i == 0 ? !items.isEmpty() : chosen.get(i).index() != chosen.get(i - 1).index() + 1;
                items.add(new Item(chosen.get(i), gap));
            }
            live |= !ended(run.getValue(), props, now);
            lastEnd = end;
        }
        if (items.isEmpty()) {
            return null;
        }
        Segment first = items.get(0).segment();
        double in = start == null ? 0 : Math.max(0, windowStart - first.startMs()) / 1000.0;   // MIN_VALUE − x 는 넘친다
        Double out = null;
        if (!live) {
            double before = 0;
            for (int i = 0; i < items.size() - 1; i++) {
                before += items.get(i).durationSec();
            }
            Segment last = items.get(items.size() - 1).segment();
            out = before + (Math.min(lastEnd, last.endMs()) - last.startMs()) / 1000.0;
            out = Math.max(out, in);
        }
        return new Playback(episodeId, List.copyOf(items), live, in, out);
    }

    static boolean ended(List<Segment> run, SegmentProperties props, Instant now) {
        boolean closed = run.stream().anyMatch(s -> s.segmentEnd() == 2 || s.segmentEnd() == 3);
        Instant lastReceived = run.stream().map(Segment::receivedAt).max(Comparator.naturalOrder()).orElse(Instant.EPOCH);
        return closed || lastReceived.plus(props.runIdle()).isBefore(now);
    }

    /** EXT-X-TARGETDURATION = ceil(가장 긴 조각 길이). */
    public int targetDurationSec() {
        return (int) Math.ceil(items.stream().mapToDouble(Item::durationSec).max().orElse(1));
    }
}
