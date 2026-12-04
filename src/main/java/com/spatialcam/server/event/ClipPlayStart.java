package com.spatialcam.server.event;

import java.time.Duration;
import java.time.Instant;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * 클립을 열 때 재생을 시작할 위치(S2, 사용자 결정 12-04): 누른 이벤트의 "자기 PRE" 시작점.
 *
 * <pre>
 *   playFromSec = max(0, 이벤트 wall_time − PRE(종류, phase) − 클립 start_time)   [초, 소수]
 * </pre>
 * <ul>
 *   <li>PRE = 엣지가 그 이벤트 앞에 붙이는 녹화 길이: Loitering STARTED 는 {@code spatialcam.clip.pre-loiter-started-sec}(3), 그 밖은
 *       {@code spatialcam.clip.pre-sec}(8). 엣지 CLIP_PRE_LOITER_SEC·CLIP_PRE_SEC 와 같은 값이어야 한다(재동결 고정 — 엣지와 같이
 *       바꿀 것). phase 를 모르는 Loitering(UNSPECIFIED·옛 엣지)은 STARTED 로 읽는다 — 문장 렌더러와 같은 규칙(proto 주석).</li>
 *   <li>기준 시각은 이벤트 발생 시각(wall_time)이다. 판정 시각(judged_wall_ms)이 아니다 — 엣지의 PRE 창은 발생 시각에서 잰다(proto 계약).</li>
 *   <li>대표 이벤트든 클립에 합쳐진(extra) 이벤트든 자기 발생 시각으로 잰다. 병합하지 않은 클립도 같은 식이다.</li>
 *   <li>클립보다 앞이면 0(정상 — 보통 클립은 PRE 부터 시작한다). 클립 길이(end − start) 이상이면 null: 대시보드는 이벤트 순간
 *       (eventTime − startTime)으로 후퇴한다. 클립 끝을 모르면 계산값 그대로 낸다.</li>
 * </ul>
 */
@Component
public class ClipPlayStart {

    static final int LOITERING = 1;

    private final Duration pre;
    private final Duration preLoiterStarted;

    public ClipPlayStart(@Value("${spatialcam.clip.pre-sec:8}") double preSec,
                         @Value("${spatialcam.clip.pre-loiter-started-sec:3}") double preLoiterStartedSec) {
        this.pre = Duration.ofMillis(Math.round(preSec * 1000));
        this.preLoiterStarted = Duration.ofMillis(Math.round(preLoiterStartedSec * 1000));
    }

    /**
     * @param type      events.type (proto EventType 번호)
     * @param phase     payload phase (proto enum 이름 또는 숫자 문자열), Loitering 이 아니면 무시
     * @param occurred  이벤트 발생 시각 (wall_time)
     * @param clipStart 클립 시작
     * @param clipEnd   클립 끝 (모르면 null)
     * @return 클립 시작으로부터 초, 또는 null(클립 길이 이상)
     */
    public Double seconds(int type, String phase, Instant occurred, Instant clipStart, Instant clipEnd) {
        if (occurred == null || clipStart == null) {
            return null;
        }
        Instant from = occurred.minus(preOf(type, phase));
        double sec = Math.max(0, Duration.between(clipStart, from).toMillis() / 1000.0);
        if (clipEnd != null && sec >= Duration.between(clipStart, clipEnd).toMillis() / 1000.0) {
            return null;
        }
        return sec;
    }

    Duration preOf(int type, String phase) {
        boolean ended = "LOITERING_PHASE_ENDED".equals(phase) || "2".equals(phase);
        return type == LOITERING && !ended ? preLoiterStarted : pre;
    }
}
