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
 * @param leadIn      지운 체류만 쓰던 조각을 보존 기간 전에 지울 때({@code SegmentGc.sweepDeleted}), 그 조각 끝에서 이만큼 뒤까지의
 *                    조각이 와 있어야 한다. <b>체류가 실제로 시작해서 조각에 처음 적히기까지의 최대 길이 H 보다 커야 한다</b> —
 *                    작으면 살아 있는 체류의 앞부분 조각이 지워질 수 있다. 엣지 기본 설정에서 H ≈ 9 s [계산]:
 *                    PRE 3 s(CLIP_PRE_LOITER_SEC) + 창 여유 1 s + 체류 판정 3.0 s(GRAPH_LOITER_DWELL_SEC) + 전송 워커가 그 체류를
 *                    수용하기까지 최대 2 s(GRPC_RPC_TIMEOUT_MS — 체류는 판정 시점이 아니라 수용 시점부터 조각에 적힌다).
 *                    여기에 자격 지연(min_seen 1.5 s)·파이프라인 지연이 더해진다 [추정]. GRAPH_LOITER_MERGE_SEC(기본 10 s)는
 *                    ENDED 를 미루는 값이라 들어가지 않는다. <b>엣지의 GRAPH_LOITER_DWELL_SEC·GRPC_RPC_TIMEOUT_MS 를 키우면 이 값도
 *                    같이 키울 것.</b> 조각 길이({@code segmentSec})와는 무관한 시간 값이다(기본 30 s)
 */
@ConfigurationProperties("spatialcam.segments")
public record SegmentProperties(@DefaultValue("3") double preSec,
                                @DefaultValue("2") double postSec,
                                @DefaultValue("60s") Duration runIdle,
                                @DefaultValue("24h") Duration orphanAfter,
                                @DefaultValue("10") int segmentSec,
                                @DefaultValue("30s") Duration leadIn) {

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
        // 하한 = 창 여유(pre-sec + 1 s) + 15 s: 엣지 기본 설정의 판정·수용 지연(약 5 s)을 넉넉히 덮지 못하는 값은 받지 않는다
        if (leadIn.toMillis() < Math.round(preSec * 1000) + 16_000 || leadIn.compareTo(Duration.ofHours(1)) > 0) {
            throw new IllegalArgumentException("spatialcam.segments.lead-in must be within pre-sec + 16s – 1h: " + leadIn);
        }
    }

    long preMs() {
        return Math.round(preSec * 1000);
    }

    long postMs() {
        return Math.round(postSec * 1000);
    }
}
