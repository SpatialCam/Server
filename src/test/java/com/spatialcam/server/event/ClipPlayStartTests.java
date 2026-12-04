package com.spatialcam.server.event;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;

import org.junit.jupiter.api.Test;

/** 재생 시작 위치 규칙(S2) — 순수 계산. PRE 8 s, 체류 STARTED 3 s(엣지 CLIP_PRE_SEC·CLIP_PRE_LOITER_SEC). */
class ClipPlayStartTests {

    private static final int LOITERING = 1;
    private static final int FALL = 2;
    private static final int TRANSIT = 3;

    private final ClipPlayStart play = new ClipPlayStart(8, 3);
    private final Instant start = Instant.parse("2026-12-04T10:00:00Z");
    private final Instant end = start.plusSeconds(60);

    @Test
    void preDependsOnTypeAndPhase() {
        Instant at = start.plusSeconds(20);

        assertThat(play.seconds(LOITERING, "LOITERING_PHASE_STARTED", at, start, end)).isEqualTo(17.0);
        assertThat(play.seconds(LOITERING, "LOITERING_PHASE_ENDED", at, start, end)).isEqualTo(12.0);
        assertThat(play.seconds(LOITERING, "2", at, start, end)).isEqualTo(12.0);              // 숫자로 저장된 ENDED
        assertThat(play.seconds(LOITERING, null, at, start, end)).isEqualTo(17.0);             // phase 모름 = STARTED
        assertThat(play.seconds(FALL, null, at, start, end)).isEqualTo(12.0);
        assertThat(play.seconds(TRANSIT, "LOITERING_PHASE_STARTED", at, start, end)).isEqualTo(12.0);   // 체류가 아니면 무시
    }

    @Test
    void secondsAreFractional() {
        assertThat(play.seconds(FALL, null, start.plusMillis(9_250), start, end)).isEqualTo(1.25);
    }

    @Test
    void preSettingsOutsideZeroToThirtySecondsAreRejected() {
        assertThatThrownBy(() -> new ClipPlayStart(-1, 3)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ClipPlayStart(8, 31)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ClipPlayStart(Double.NaN, 3)).isInstanceOf(IllegalArgumentException.class);
        assertThat(new ClipPlayStart(0, 30).seconds(FALL, null, start.plusSeconds(5), start, end)).isEqualTo(5.0);
    }

    /** 보통 클립은 PRE 부터 시작한다 → 0. 앞이면 음수가 아니라 0. */
    @Test
    void aStartBeforeTheClipIsZero() {
        assertThat(play.seconds(FALL, null, start.plusSeconds(8), start, end)).isEqualTo(0.0);
        assertThat(play.seconds(FALL, null, start.plusSeconds(2), start, end)).isEqualTo(0.0);
        assertThat(play.seconds(FALL, null, start.minusSeconds(30), start, end)).isEqualTo(0.0);
    }

    /** 클립 길이 이상이면 null(화면은 이벤트 순간으로 후퇴). 끝을 모르면 계산값 그대로. */
    @Test
    void atOrBeyondTheClipLengthIsNullUnlessTheEndIsUnknown() {
        assertThat(play.seconds(FALL, null, start.plusSeconds(68), start, end)).isNull();      // 정확히 길이
        assertThat(play.seconds(FALL, null, start.plusSeconds(90), start, end)).isNull();
        assertThat(play.seconds(FALL, null, start.plusSeconds(67), start, end)).isEqualTo(59.0);
        assertThat(play.seconds(FALL, null, start.plusSeconds(90), start, null)).isEqualTo(82.0);
    }
}
