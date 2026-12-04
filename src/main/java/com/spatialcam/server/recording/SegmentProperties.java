package com.spatialcam.server.recording;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * 연속 녹화 조각의 서버 설정(Proto 85ac1eb ClipHeader 14–18).
 *
 * @param preSec      체류 창 앞 여유 = 엣지 CLIP_PRE_LOITER_SEC 와 같게(기본 3). 창 시작 = 체류 시작 − pre − 1 s
 * @param postSec     체류 창 뒤 꼬리 = 엣지 CLIP_POST_SEC 와 같게(기본 2). 창 끝 = min(ENDED + post, 그 run 에서 적힌 마지막 조각 끝)
 * @param runIdle     RUN_END·INTERRUPTED 없이 이만큼 새 조각이 없으면 run 이 끝난 것으로 본다(재생 목록 ENDLIST)
 * @param orphanAfter 수신 후 이만큼 지나도 연결된 체류의 이벤트가 하나도 없으면 GC 가 지운다
 * @param segmentSec  조각 길이 = 엣지 CLIP_STAY_SEGMENT_SEC 와 같게(기본 10). 재생 목록 TARGETDURATION 을 segmentSec + 1 로 고정한다
 *                    (키프레임 단위라 최대 + 1 GOP — 녹화 중에 값이 바뀌지 않게)
 */
@ConfigurationProperties("spatialcam.segments")
public record SegmentProperties(@DefaultValue("3") double preSec,
                                @DefaultValue("2") double postSec,
                                @DefaultValue("60s") Duration runIdle,
                                @DefaultValue("24h") Duration orphanAfter,
                                @DefaultValue("10") int segmentSec) {

    public SegmentProperties {
        if (!(preSec >= 0 && preSec <= 60) || !(postSec >= 0 && postSec <= 60)) {
            throw new IllegalArgumentException("spatialcam.segments.pre-sec/post-sec must be within 0–60: " + preSec + "/" + postSec);
        }
        if (segmentSec < 1 || segmentSec > 60) {
            throw new IllegalArgumentException("spatialcam.segments.segment-sec must be within 1–60: " + segmentSec);
        }
        if (runIdle.compareTo(Duration.ofSeconds(10)) < 0 || orphanAfter.compareTo(Duration.ofHours(1)) < 0) {
            throw new IllegalArgumentException("spatialcam.segments.run-idle >= 10s and orphan-after >= 1h");
        }
    }

    long preMs() {
        return Math.round(preSec * 1000);
    }

    long postMs() {
        return Math.round(postSec * 1000);
    }
}
