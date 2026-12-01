package com.spatialcam.server.device;

import java.time.Clock;
import java.time.Duration;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.LongSupplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 인증에 성공한 기기의 cameras.last_seen_at 기록 — 기기마다 간격(기본 60 s)에 한 번만 쓴다.
 * <ul>
 *   <li>1차: 메모리의 "마지막으로 쓰려 한 시각" — 간격 안이면 쿼리 자체를 생략한다(매 RPC 마다 DB 쓰기 없음).</li>
 *   <li>2차: 조건부 UPDATE({@link DeviceCredentialStore#touchLastSeen}) — 재시작·여러 인스턴스에서도 쓰기가 몰리지 않게.</li>
 *   <li>실패는 삼킨다(WARN 은 실패가 시작될 때 한 번, 회복되면 INFO) — 연결 상태 표시는 부가 기능이라 수신을 막지 않는다.</li>
 * </ul>
 * 메모리 표의 키는 인증에 성공한 camera_id 뿐이라 크기는 출고된 카메라 수를 넘지 않는다.
 */
public class LastSeenRecorder {

    private static final Logger log = LoggerFactory.getLogger(LastSeenRecorder.class);

    private final DeviceCredentialStore store;
    private final Duration interval;
    private final Clock clock;
    private final LongSupplier nanoTime;
    private final ConcurrentHashMap<String, Long> lastAttempt = new ConcurrentHashMap<>();
    private final AtomicBoolean failing = new AtomicBoolean();

    public LastSeenRecorder(DeviceCredentialStore store, Duration interval) {
        this(store, interval, Clock.systemUTC(), System::nanoTime);
    }

    LastSeenRecorder(DeviceCredentialStore store, Duration interval, Clock clock, LongSupplier nanoTime) {
        this.store = store;
        this.interval = interval;
        this.clock = clock;
        this.nanoTime = nanoTime;
    }

    /** 인증 성공마다 부른다. 간격 안이면 아무것도 하지 않는다. */
    public void seen(String cameraId) {
        long now = nanoTime.getAsLong();
        long intervalNanos = interval.toNanos();
        boolean[] due = {false};
        lastAttempt.compute(cameraId, (id, last) -> {
            if (last == null || now - last >= intervalNanos) {
                due[0] = true;
                return now;
            }
            return last;
        });
        if (!due[0]) {
            return;
        }
        try {
            store.touchLastSeen(cameraId, clock.instant(), interval);
            if (failing.compareAndSet(true, false)) {
                log.info("device last-seen recording recovered");
            }
        } catch (RuntimeException e) {
            if (failing.compareAndSet(false, true)) {
                log.warn("could not record device last-seen ({}); retrying on later calls", e.getClass().getName());
            }
        }
    }
}
