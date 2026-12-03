package com.spatialcam.server.camera;

import java.util.List;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/**
 * 기동 시 1회: '-' 경계로 겹치는 camera_id 쌍(cam-1 ↔ cam-1-2)이 이미 있으면 경고한다. 출고 검사({@link CameraStore#provision})
 * 이전에 만들어진 행이 대상이다 — 마이그레이션으로 거부하지 않는다(기존 기기 인증이 끊긴다).
 *
 * <p>위험: 짧은 쪽 기기가 긴 쪽의 event_id("cam-1-2-…")를 접두어 검사에 통과시킨다. 남의 데이터를 읽거나 덮어쓰지는 못하지만
 * (event_id 소유 카메라 검사·카메라 join 읽기), id 를 맞혀 선점하면 긴 쪽 기기의 이벤트·클립이 PERMISSION_DENIED 로 버려진다.
 *
 * <p>운영 확인: 이 경고가 보이거나 배포 전에 —
 * <pre>
 *   select a.camera_id, b.camera_id from cameras a
 *   join cameras b on starts_with(b.camera_id, a.camera_id || '-');
 * </pre>
 * 결과가 있으면 한쪽 기기를 새 id 로 다시 출고(엣지 CAMERA_ID 변경)하는 것을 사람이 정한다. 점검 실패는 기동을 막지 않는다.
 */
@Slf4j
@Component
@RequiredArgsConstructor
class CameraIdOverlapCheck {

    static final int MAX_PAIRS = 20;

    private final CameraStore store;

    @EventListener(ApplicationReadyEvent.class)
    void warnAboutOverlappingIds() {
        try {
            List<String[]> pairs = store.overlappingPairs(MAX_PAIRS + 1);
            if (pairs.isEmpty()) {
                return;
            }
            for (String[] p : pairs.subList(0, Math.min(pairs.size(), MAX_PAIRS))) {
                log.warn("camera ids overlap at a '-' boundary: '{}' is a prefix of '{}' — the event_id prefix check "
                        + "cannot tell these devices apart; re-provision one of them (see CameraIdOverlapCheck)", p[0], p[1]);
            }
            if (pairs.size() > MAX_PAIRS) {
                log.warn("more than {} overlapping camera id pairs; query cameras for the rest", MAX_PAIRS);
            }
        } catch (RuntimeException e) {
            log.warn("camera id overlap check failed: {}", e.toString());
        }
    }
}
