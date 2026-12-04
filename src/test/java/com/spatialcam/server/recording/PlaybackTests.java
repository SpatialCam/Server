package com.spatialcam.server.recording;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.spatialcam.server.recording.RecordingStore.EpisodeTimes;
import com.spatialcam.server.recording.RecordingStore.Raw;
import com.spatialcam.server.recording.RecordingStore.Segment;

/** 체류 창 계산(Proto 85ac1eb episode_ids 주석) — pre 3 s, post 2 s, run-idle 60 s. 조각 10 s. */
class PlaybackTests {

    static final SegmentProperties PROPS = new SegmentProperties(3, 2, Duration.ofSeconds(60), Duration.ofHours(24));
    static final long T = 1_000_000_000L;
    static final Instant NOW = Instant.ofEpochMilli(T + 3_600_000);   // 한참 뒤 — idle 로 끝난 run

    @Test
    void windowStartsBeforeTheStayAndEndsAtEndedPlusPost() {
        // 체류 시작 T+25 s → 창 시작 T+21 s(pre 3 + 1). ENDED T+48 s → 끝 T+50 s. 적힌 마지막 조각 끝 T+60 s
        List<Segment> run = List.of(seg("r1", 0, 0, 10, 1), seg("r1", 1, 10, 20, 1), seg("r1", 2, 20, 30, 1),
                seg("r1", 3, 30, 40, 1), seg("r1", 4, 40, 50, 1), seg("r1", 5, 50, 60, 2));
        Playback p = Playback.of("ep", raw(new EpisodeTimes(T + 25_000, T + 28_000, T + 48_000), Map.of("r1", run),
                Map.of("r1", T + 60_000)), PROPS, NOW);

        // [21, 50) 과 겹침: 2,3,4 (5 는 50 에서 시작 — 겹치지 않음). 적히지 않은 앞 조각(2)도 창으로 들어온다
        assertThat(p.items()).extracting(i -> i.segment().index()).containsExactly(2, 3, 4);
        assertThat(p.items()).noneMatch(Playback.Item::discontinuity);
        assertThat(p.live()).isFalse();
        assertThat(p.inSec()).isEqualTo(1.0);     // 21 − 20
        assertThat(p.outSec()).isEqualTo(30.0);   // 2 조각(20 s) + (50 − 40)
        assertThat(p.targetDurationSec()).isEqualTo(10);
    }

    /** 진행 중: ENDED 없음 → 적힌 마지막 조각까지, run 이 안 끝났으면 live·outSec null. */
    @Test
    void openStayIsLiveWithoutOut() {
        Instant now = Instant.ofEpochMilli(T + 21_000);
        List<Segment> run = List.of(seg("r1", 0, 0, 10, 1, T + 10_500), seg("r1", 1, 10, 20, 1, T + 20_500));
        Playback p = Playback.of("ep", raw(new EpisodeTimes(T + 5_000, T + 8_000, null), Map.of("r1", run),
                Map.of("r1", T + 20_000)), PROPS, now);

        assertThat(p.items()).hasSize(2);
        assertThat(p.live()).isTrue();
        assertThat(p.outSec()).isNull();
        assertThat(p.inSec()).isEqualTo(1.0);   // 5 − 3 − 1
    }

    /** 다른 run 은 시각이 겹쳐도 그 run 에 적히지 않았으면 빠지고(raw 에 없음), 적힌 run 사이·빠진 index 는 끊김. */
    @Test
    void runsAndIndexGapsAreDiscontinuities() {
        Map<String, List<Segment>> runs = new LinkedHashMap<>();
        runs.put("r2", List.of(seg("r2", 0, 100, 110, 1), seg("r2", 1, 110, 120, 3)));
        runs.put("r1", List.of(seg("r1", 0, 0, 10, 1), seg("r1", 2, 20, 30, 2)));   // index 1 빠짐
        Playback p = Playback.of("ep", raw(new EpisodeTimes(T + 4_000, null, null), runs,
                Map.of("r1", T + 30_000, "r2", T + 120_000)), PROPS, NOW);

        assertThat(p.items()).extracting(i -> i.segment().runId() + "/" + i.segment().index() + (i.discontinuity() ? "|" : ""))
                .containsExactly("r1/0", "r1/2|", "r2/0|", "r2/1");
        assertThat(p.live()).isFalse();   // r1 RUN_END, r2 INTERRUPTED
    }

    /** 모르는 형식은 빼고, episode_start 가 없으면 STARTED + 0.5 s, 체류 이벤트가 없으면 시작 제한 없음. */
    @Test
    void unknownTypesAndMissingStartTimes() {
        List<Segment> run = List.of(seg("r1", 0, 0, 10, 1), new Segment("r1", 1, T + 10_000, T + 20_000, 2, "video/x-future",
                0, 100, "k", NOW));
        Playback fromStarted = Playback.of("ep", raw(new EpisodeTimes(0L, T + 9_500, null), Map.of("r1", run),
                Map.of("r1", T + 20_000)), PROPS, NOW);
        assertThat(fromStarted.items()).extracting(i -> i.segment().index()).containsExactly(0);
        assertThat(fromStarted.inSec()).isEqualTo(6.0);   // 9.5 + 0.5 − 3 − 1

        Playback noEvents = Playback.of("ep", raw(new EpisodeTimes(null, null, null), Map.of("r1", run),
                Map.of("r1", T + 20_000)), PROPS, NOW);
        assertThat(noEvents.inSec()).isZero();

        Playback onlyUnknown = Playback.of("ep", raw(new EpisodeTimes(null, null, null), Map.of("r1", run.subList(1, 2)),
                Map.of("r1", T + 20_000)), PROPS, NOW);
        assertThat(onlyUnknown).isNull();
    }

    private static Raw raw(EpisodeTimes t, Map<String, List<Segment>> runs, Map<String, Long> lastWritten) {
        return new Raw(t, runs, lastWritten);
    }

    private static Segment seg(String run, int index, int fromSec, int toSec, int end) {
        return seg(run, index, fromSec, toSec, end, T + toSec * 1000L);
    }

    private static Segment seg(String run, int index, int fromSec, int toSec, int end, long receivedMs) {
        return new Segment(run, index, T + fromSec * 1000L, T + toSec * 1000L, end, "video/mp2t", 0, 1000,
                "segments/c/" + run + "/" + index + ".ts", Instant.ofEpochMilli(receivedMs));
    }
}
