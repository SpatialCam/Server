package com.spatialcam.server.device;

import java.time.Duration;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 기기 인증 로그 — 빈도를 묶는다. 엣지는 실패하면 30 s 부터 backoff 하고, 공격 홍수는 초당 수백 건일 수 있다.
 * <ul>
 *   <li>실패: 창(기본 60 s)의 첫 건은 바로 WARN(camera_id·peer), 그 뒤 건은 세었다가 창이 지나면 요약 1줄(camera_id·peer 표본
 *       각 최대 5개 — 첫 건이 정상 기기의 일시 실패여도 같은 창의 공격자 주소가 남게). 한 창에 많아야 2줄.</li>
 *   <li>성공: 기동 후·그 기기의 실패 뒤 첫 성공만 INFO. 매 RPC 는 남기지 않는다.</li>
 *   <li>과부하·자격 증명 조회 실패(DB): 실패와 같은 방식의 창.</li>
 * </ul>
 * 비밀번호는 이 클래스에 들어오지도 않는다. camera_id 는 공격자 입력이므로 출고 형식이 아니면 {@code <invalid>} 로 바꾼다
 * (로그 주입 방지).
 */
final class DeviceAuthLog {

    private static final Logger log = LoggerFactory.getLogger(DeviceAuthInterceptor.class);
    private static final int MAX_SAMPLES = 5;

    private final long windowNanos;
    private final LongSupplier nanoTime;
    private final Set<String> authenticated = ConcurrentHashMap.newKeySet();
    private final Window rejected = new Window();
    private final Window overloaded = new Window();
    private final Window unavailable = new Window();

    DeviceAuthLog(Duration window, LongSupplier nanoTime) {
        this.windowNanos = window.toNanos();
        this.nanoTime = nanoTime;
    }

    void authenticated(String cameraId) {
        if (authenticated.add(cameraId)) {
            log.info("device authenticated camera='{}'", cameraId);
        }
    }

    void rejected(String cameraId, String peer) {
        String id = safe(cameraId);
        authenticated.remove(id);
        Report r = rejected.record(id, peer);
        if (r.first()) {
            log.warn("device authentication failed camera='{}' peer={} (further failures are summarized)", id, peer);
        } else if (r.count() > 0) {
            log.warn("{} more device authentication failures since the last report (cameras: {}; peers: {})", r.count(),
                    r.samples(), r.peers());
        }
    }

    void overloaded() {
        Report r = overloaded.record("-", null);
        if (r.first()) {
            log.warn("device authentication overloaded (too many concurrent secret checks) -> RESOURCE_EXHAUSTED");
        } else if (r.count() > 0) {
            log.warn("{} more device authentications refused as overloaded since the last report", r.count());
        }
    }

    void unavailable(Throwable e) {
        Report r = unavailable.record("-", null);
        if (r.first()) {
            // 메시지는 남기지 않는다 — 어떤 값이 섞일지 보장할 수 없다
            log.warn("device authentication could not read credentials ({}) -> UNAVAILABLE", e.getClass().getName());
        } else if (r.count() > 0) {
            log.warn("{} more device authentications could not read credentials since the last report -> UNAVAILABLE",
                    r.count());
        }
    }

    static String safe(String cameraId) {
        return DeviceAuthenticator.wellFormedCameraId(cameraId) ? cameraId : "<invalid>";
    }

    /** first = 창의 첫 건(바로 남김), count > 0 = 창이 지나 요약할 건수, 둘 다 아니면 세기만. */
    private record Report(boolean first, long count, String samples, String peers) {

        static final Report COUNTED = new Report(false, 0, "", "");
    }

    private final class Window {

        private boolean open;
        private long startedAt;
        private long count;
        private final Set<String> samples = new LinkedHashSet<>();
        private final Set<String> peers = new LinkedHashSet<>();

        /** peer = 로그용 주소(이미 주소 모양으로 거른 값 또는 InetAddress 문자열), 없으면 null. */
        synchronized Report record(String sample, String peer) {
            long now = nanoTime.getAsLong();
            if (!open || (count == 0 && now - startedAt >= windowNanos)) {
                open = true;
                startedAt = now;
                count = 0;
                samples.clear();
                peers.clear();
                return new Report(true, 0, "", "");
            }
            count++;
            if (samples.size() < MAX_SAMPLES) {
                samples.add(sample);
            }
            if (peer != null && peers.size() < MAX_SAMPLES) {
                peers.add(peer);
            }
            if (now - startedAt >= windowNanos) {
                Report r = new Report(false, count, String.join(", ", samples), String.join(", ", peers));
                open = false;   // 다음 건은 새 창의 첫 건으로 자세히 남긴다
                return r;
            }
            return Report.COUNTED;
        }
    }
}
