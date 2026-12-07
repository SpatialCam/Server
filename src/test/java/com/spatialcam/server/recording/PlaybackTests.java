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

    static final SegmentProperties PROPS = new SegmentProperties(3, 2, Duration.ofSeconds(60), Duration.ofHours(24), 10, Duration.ofSeconds(30));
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
        assertThat(p.inSec()).isEqualTo(2.0);     // 재생 시작 = 25 − 3 = 22 → 22 − 20 (1 s 는 연결 여유일 뿐)
        assertThat(p.outSec()).isEqualTo(30.0);   // 2 조각(20 s) + (50 − 40)
        assertThat(p.targetDurationSec()).isEqualTo(11);   // segment-sec + 1 이 하한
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
        assertThat(p.inSec()).isEqualTo(2.0);   // 5 − 3
    }

    /** 다른 run 은 시각이 겹쳐도 그 run 에 적히지 않았으면 빠지고(raw 에 없음), 적힌 run 사이·빠진 index 는 끊김. */
    @Test
    void runsAndIndexGapsAreDiscontinuities() {
        Map<String, List<Segment>> runs = new LinkedHashMap<>();
        runs.put("r2", List.of(seg("r2", 0, 100, 110, 1), seg("r2", 1, 110, 120, 3)));
        runs.put("r1", List.of(seg("r1", 0, 0, 10, 1), seg("r1", 2, 20, 30, 2)));   // index 1 빠짐
        Playback p = Playback.of("ep", raw(new EpisodeTimes(T + 5_000, null, null), runs,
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
        assertThat(fromStarted.inSec()).isEqualTo(7.0);   // 9.5 + 0.5 − 3

        // 체류 시작을 모르면(STARTED·ENDED 둘 다 아직 없음) 연결하지 않는다(검토 S2 — run 처음부터 전부 붙지 않게)
        assertThat(Playback.of("ep", raw(new EpisodeTimes(null, null, null), Map.of("r1", run),
                Map.of("r1", T + 20_000)), PROPS, NOW)).isNull();

        Playback onlyUnknown = Playback.of("ep", raw(new EpisodeTimes(T, null, null), Map.of("r1", run.subList(1, 2)),
                Map.of("r1", T + 20_000)), PROPS, NOW);
        assertThat(onlyUnknown).isNull();
    }

    /**
     * 검토 S1: 같은 run 의 다른 체류(B)가 계속 머물러 run 이 열려 있어도, ENDED + POST 까지 조각이 온 체류(A)는 끝난 것 —
     * live 아님·outSec 있음(재생 목록 ENDLIST). 상한에 걸려 더 적히지 않는 체류도(창 끝 뒤 조각이 있음) 끝난 것.
     */
    @Test
    void aStayEndsEvenWhileItsRunContinuesForAnother() {
        Instant now = Instant.ofEpochMilli(T + 60_500);
        List<Segment> run = List.of(seg("r1", 0, 0, 10, 1, T + 10_500), seg("r1", 1, 10, 20, 1, T + 20_500),
                seg("r1", 2, 20, 30, 1, T + 30_500), seg("r1", 3, 30, 40, 1, T + 40_500),
                seg("r1", 4, 40, 50, 1, T + 50_500), seg("r1", 5, 50, 60, 1, T + 60_400));
        // A: ENDED 25 → 끝 27, 적힌 마지막 조각 끝 30(넘치게 적힘 — ENDED 확정 지연)
        Playback a = Playback.of("A", raw(new EpisodeTimes(T + 5_000, null, T + 25_000), Map.of("r1", run),
                Map.of("r1", T + 30_000)), PROPS, now);
        assertThat(a.live()).isFalse();
        assertThat(a.outSec()).isEqualTo(27.0);   // 목록 = 0~10, 10~20, 20~30 → 끝 27 은 2 조각(20) + 7
        // 상한: ENDED 없음, 적힌 마지막 끝 20 인데 run 은 60 까지 — 더 적히지 않는 체류
        Playback capped = Playback.of("C", raw(new EpisodeTimes(T + 5_000, null, null), Map.of("r1", run),
                Map.of("r1", T + 20_000)), PROPS, now);
        assertThat(capped.live()).isFalse();
        // B: 아직 열린 체류(적힌 마지막 조각 = run 의 마지막, 방금 받음)
        Playback b = Playback.of("B", raw(new EpisodeTimes(T + 35_000, null, null), Map.of("r1", run),
                Map.of("r1", T + 60_000)), PROPS, now);
        assertThat(b.live()).isTrue();
        assertThat(b.outSec()).isNull();
    }

    /** 검토 S3: 녹화 중 목록은 같은 run 의 첫 빈 index 직전까지(늦은 조각이 목록 중간에 끼지 않게). 끝나면 끊김 표시로 모두. */
    @Test
    void liveListStopsBeforeTheFirstMissingIndex() {
        List<Segment> run = List.of(seg("r1", 0, 0, 10, 1, NOW.toEpochMilli() - 3000), seg("r1", 2, 20, 30, 1, NOW.toEpochMilli() - 1000));
        Playback live = Playback.of("ep", raw(new EpisodeTimes(T + 5_000, null, null), Map.of("r1", run),
                Map.of("r1", T + 30_000)), PROPS, NOW);
        assertThat(live.live()).isTrue();
        assertThat(live.items()).extracting(i -> i.segment().index()).containsExactly(0);
        assertThat(live.targetDurationSec()).isEqualTo(11);   // segment-sec + 1 고정

        List<Segment> closed = List.of(run.get(0), seg("r1", 2, 20, 30, 2, NOW.toEpochMilli() - 1000));
        Playback ended = Playback.of("ep", raw(new EpisodeTimes(T + 5_000, null, null), Map.of("r1", closed),
                Map.of("r1", T + 30_000)), PROPS, NOW);
        assertThat(ended.live()).isFalse();
        assertThat(ended.items()).extracting(Playback.Item::discontinuity).containsExactly(false, true);
    }

    /**
     * 검토 dd29aa3 S3·864107b: 녹화 중인데 창의 앞 조각(index 0)이 아직 안 왔으면, 뒤 조각을 받은 뒤 30 s 까지는 재생할 것 없음(나중에
     * 앞에 끼어들지 않게). 30 s 가 지나면 있는 것부터 낸다(끝내 유실돼도 재생이 막히지 않게).
     */
    @Test
    void liveListWaitsBrieflyForTheLeadingSegment() {
        Instant received = Instant.ofEpochMilli(T + 21_000);
        List<Segment> run = List.of(seg("r1", 1, 10, 20, 1, received.toEpochMilli()));
        Raw r = raw(new EpisodeTimes(T + 5_000, null, null), Map.of("r1", run), Map.of("r1", T + 20_000));

        // 기다리는 동안은 재생할 것 없음(피드 recording null, m3u8 404) — 조각 0개 live 목록을 내지 않는다
        assertThat(Playback.of("ep", r, PROPS, received.plusSeconds(10))).isNull();

        Playback gaveUp = Playback.of("ep", r, PROPS, received.plusSeconds(31));
        assertThat(gaveUp.items()).extracting(i -> i.segment().index()).containsExactly(1);

        // 조각 1 이 창 시작부터 덮으면(창 시작 = 14 − 4 = 10 s = 조각 1 의 start) 앞 조각이 필요 없어 기다리지 않는다
        Raw early = raw(new EpisodeTimes(T + 14_000, null, null), Map.of("r1", run), Map.of("r1", T + 20_000));
        assertThat(Playback.of("ep", early, PROPS, received.plusSeconds(1)).items()).hasSize(1);
    }

    /**
     * 엣지가 체류를 "덮이지 않음"으로 보고 자기 클립을 따로 보내면서도, 그 체류 id 를 뒤 run 의 조각(주로 RUN_END)에 적어 보내는
     * 경우(12-05 재동결 질의). 체류 5~15 s(ENDED 15 → 끝 17), 적힌 조각은 새 run 의 40~50 s 뿐.
     * <ul>
     *   <li>ENDED 가 있으면: 창 [1, 17) 과 겹치는 조각이 없어 run 을 건너뛰고 → null(피드 recording 없음, m3u8 404).
     *       빈·음수 구간은 생기지 않는다.</li>
     *   <li>ENDED 가 아직 없으면(이벤트가 조각보다 늦게 옴): 끝 = 적힌 마지막 조각 끝(진행 중 취급)이라 체류와 무관한 40~50 s 가
     *       붙는다 — <b>현재 동작을 고정</b>하는 단언이다. ENDED 가 오면 다음 계산부터 첫 경우가 된다. 서버에서 막을지(거리 검사)
     *       엣지에서 적지 않을지는 사용자 결정 대기 — 바꾸면 이 단언을 함께 바꾼다.</li>
     * </ul>
     */
    @Test
    void aStayListedOnlyOnALaterRunGetsNoRecordingOnceItsEndIsKnown() {
        List<Segment> later = List.of(seg("r2", 0, 40, 50, 2));
        Map<String, Long> lastWritten = Map.of("r2", T + 50_000);

        assertThat(Playback.of("ep", raw(new EpisodeTimes(T + 5_000, T + 8_000, T + 15_000), Map.of("r2", later),
                lastWritten), PROPS, NOW)).isNull();

        Playback beforeEnded = Playback.of("ep", raw(new EpisodeTimes(T + 5_000, T + 8_000, null), Map.of("r2", later),
                lastWritten), PROPS, NOW);
        assertThat(beforeEnded.items()).extracting(i -> i.segment().runId() + "/" + i.segment().index())
                .containsExactly("r2/0");
        assertThat(beforeEnded.live()).isFalse();        // RUN_END 로 닫힌 run
        assertThat(beforeEnded.inSec()).isEqualTo(0.0);  // 체류 시작 − PRE(2 s)가 조각보다 앞 → 0 으로 자름
        assertThat(beforeEnded.outSec()).isEqualTo(10.0);
    }

    /** 저장소가 주는 run 요약을 조각 목록에서 만든다(닫힘·마지막 수신·가장 늦은 start). */
    private static Raw raw(EpisodeTimes t, Map<String, List<Segment>> runs, Map<String, Long> lastWritten) {
        Map<String, RecordingStore.Run> out = new LinkedHashMap<>();
        runs.forEach((id, segs) -> out.put(id, new RecordingStore.Run(segs, lastWritten.get(id),
                segs.stream().anyMatch(s -> s.segmentEnd() == 2 || s.segmentEnd() == 3),
                segs.stream().map(Segment::receivedAt).max(Instant::compareTo).orElseThrow(),
                segs.stream().mapToLong(Segment::startMs).max().orElseThrow())));
        return new Raw(t, out);
    }

    private static Segment seg(String run, int index, int fromSec, int toSec, int end) {
        return seg(run, index, fromSec, toSec, end, T + toSec * 1000L);
    }

    private static Segment seg(String run, int index, int fromSec, int toSec, int end, long receivedMs) {
        return new Segment(run, index, T + fromSec * 1000L, T + toSec * 1000L, end, "video/mp2t", 0, 1000,
                "segments/c/" + run + "/" + index + ".ts", Instant.ofEpochMilli(receivedMs));
    }
}
