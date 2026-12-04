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
 *   <li>창 시작 = episode_start_wall_ms(STARTED·ENDED 어느 쪽에서든, 0·없음이면 STARTED 발생 + 0.5 s) − PRE − 1 s.
 *       체류 시작을 모르면(이벤트가 아직 없음) 연결하지 않는다.</li>
 *   <li>그 episode 가 적힌 run 마다 끝 = min(ENDED + POST, 그 run 에서 적힌 마지막 조각 끝), ENDED 가 없으면 뒤쪽.</li>
 *   <li>그 run 안에서 [시작, 끝] 과 겹치는 조각(적히지 않은 앞 조각 포함). 다른 run 은 시각이 겹쳐도 넣지 않는다.</li>
 *   <li>재생 가능한 형식(TS·fMP4)만. run 순서 = 첫 조각 시작 순. run 사이와 index 가 빠진 곳에 discontinuity.</li>
 *   <li>live = 넣은 run 중 하나라도 그 체류가 아직 안 끝남({@link #stayEnded}) — 재생 목록의 ENDLIST 와 같은 판정.</li>
 *   <li>inSec = 재생 목록 시간축에서 체류 시작 − PRE, outSec = 창 끝. live 면 outSec null.</li>
 * </ul>
 *
 * @param items 재생 순서의 조각과 그 앞의 끊김 여부
 */
public record Playback(String episodeId, List<Item> items, boolean live, double inSec, Double outSec, int minTargetSec) {

    public static final Set<String> PLAYABLE = Set.of("video/mp2t", "video/mp4");

    public record Item(Segment segment, boolean discontinuity) {
        public double durationSec() {
            return (segment.endMs() - segment.startMs()) / 1000.0;
        }
    }

    /**
     * @return 재생할 조각이 없거나, 체류 시작을 모르거나(이벤트가 아직 없음 — 연결하지 않는다), 녹화 중인데 창의 앞 조각을 기다리는
     *         중이면 null
     */
    static Playback of(String episodeId, Raw raw, SegmentProperties props, Instant now) {
        RecordingStore.EpisodeTimes t = raw.times();
        Long start = t.episodeStartMs() != null && t.episodeStartMs() > 0 ? t.episodeStartMs()
                : t.startedMs() != null ? Long.valueOf(t.startedMs() + 500) : null;
        if (start == null) {
            return null;
        }
        long windowStart = start - linkMarginMs(props);

        List<Map.Entry<String, RecordingStore.Run>> runs = new ArrayList<>(raw.runs().entrySet());
        runs.sort(Comparator.comparingLong(e -> e.getValue().segments().stream().mapToLong(Segment::startMs).min()
                .orElse(Long.MAX_VALUE)));

        List<Item> items = new ArrayList<>();
        boolean live = false;
        long lastEnd = Long.MIN_VALUE;   // 마지막으로 넣은 run 의 창 끝
        for (Map.Entry<String, RecordingStore.Run> e : runs) {
            RecordingStore.Run run = e.getValue();
            long end = t.endedMs() == null ? run.lastWrittenEnd() : Math.min(t.endedMs() + props.postMs(), run.lastWrittenEnd());
            List<Segment> chosen = run.segments().stream()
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
            live |= !stayEnded(run, t, end, props, now);
            lastEnd = end;
        }
        if (items.isEmpty()) {
            return null;
        }
        if (live) {
            items = untilFirstGap(items);
            Segment head = items.get(0).segment();
            // 창의 앞 조각이 아직 안 왔으면(검토 dd29aa3 S3) 잠시 "재생할 것 없음"(피드 recording null, m3u8 404) — 나중에 목록 앞에
            // 끼어들면 MEDIA-SEQUENCE 0·EVENT 를 어기고, 조각 0개 live 목록은 hls.js LEVEL_EMPTY_ERROR·Safari 오류가 난다(검토 864107b).
            // 화면은 그동안 STARTED 클립을 보이고, 다음 조각 신호(event.updated)로 다시 받는다. 무한정 기다리지는 않는다: 뒤 조각을
            // 받은 지 LEADING_WAIT 가 지나면 있는 것부터(끝내 유실된 조각이 재생을 막지 않게)
            boolean missingHead = head.index() > 0 && head.startMs() > windowStart;
            if (missingHead && now.isBefore(head.receivedAt().plus(LEADING_WAIT))) {
                return null;
            }
        }
        Segment first = items.get(0).segment();
        // 재생 시작은 시작 − PRE(1 s 는 연결 여유일 뿐 — 검토 nit)
        double in = Math.max(0, start - props.preMs() - first.startMs()) / 1000.0;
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
        return new Playback(episodeId, List.copyOf(items), live, in, out, props.segmentSec() + 1);
    }

    /**
     * 녹화 중 목록은 첫 빈 index 직전까지만(검토 S3): MEDIA-SEQUENCE 가 0 고정이라 늦게 온 조각이 목록 중간에 끼면 hls.js 의 순번이
     * 어긋난다. 빈 곳 뒤는 빈 곳이 채워지거나 체류가 끝나(ENDLIST — 끝난 목록은 끊김 표시로 모두 낸다) 나온다. run 경계의
     * 끊김(앞 run 은 이미 끝남)은 남긴다.
     */
    static List<Item> untilFirstGap(List<Item> items) {
        for (int i = 1; i < items.size(); i++) {
            Item cur = items.get(i);
            if (cur.discontinuity() && cur.segment().runId().equals(items.get(i - 1).segment().runId())) {
                return items.subList(0, i);
            }
        }
        return items;
    }

    /** 녹화 중 목록에서 창의 앞 조각을 기다리는 최대 시간(그 뒤 조각의 수신 기준). */
    static final java.time.Duration LEADING_WAIT = java.time.Duration.ofSeconds(30);

    /** 창 시작 = 체류 시작 − PRE − 1 s(키프레임 정렬·시각 어긋남 여유). */
    static long linkMarginMs(SegmentProperties props) {
        return props.preMs() + 1000;
    }

    /**
     * 이 run 에서 그 체류의 영상이 다 왔는가(검토 S1 — run 이 아니라 체류 기준. 같은 run 의 다른 체류가 계속 머물러도 끝난 체류는
     * 끝난 것으로). 다음 중 하나:
     * <ul>
     *   <li>run 이 끝남(RUN_END·INTERRUPTED, 또는 run-idle 동안 새 조각 없음 — 잠정, 늦은 조각이 오면 다시 계산)</li>
     *   <li>ENDED 가 있고 ENDED + POST 까지 적힌 조각이 왔음</li>
     *   <li>그 run 에 창 끝 뒤에서 시작하는 조각이 있음(상한에 걸렸거나 더 이상 적히지 않음)</li>
     * </ul>
     */
    static boolean stayEnded(RecordingStore.Run run, RecordingStore.EpisodeTimes t, long end, SegmentProperties props,
                             Instant now) {
        boolean runEnded = run.closed() || run.lastReceived().plus(props.runIdle()).isBefore(now);
        boolean endedCovered = t.endedMs() != null && t.endedMs() + props.postMs() <= run.lastWrittenEnd();
        return runEnded || endedCovered || run.maxStart() >= end;
    }

    /** EXT-X-TARGETDURATION = ceil(가장 긴 조각 길이). */
    public int targetDurationSec() {
        return Math.max(minTargetSec, (int) Math.ceil(items.stream().mapToDouble(Item::durationSec).max().orElse(1)));
    }
}
