package com.spatialcam.server.search;

import java.time.Clock;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;

/**
 * 외부 해석기(LLM) 호출 상한 — 비용·DoS 방어(검토 S-2). 해석은 요청 스레드에서 최대 timeout 만큼 막히고 QueryGate(임베딩 동시 수)
 * 밖에 있으므로 따로 묶는다. <b>기다리지 않는다</b>: 자리가 없거나 사용자 상한을 넘으면 바로 거절 → 호출 측이 규칙 해석(BUSY).
 *
 * <ul>
 *   <li>동시 호출 수: {@code maxConcurrent} (Semaphore.tryAcquire, 대기 없음).</li>
 *   <li>사용자별 분당 호출 수: {@code perUserPerMinute} — 고정 창(벽시계 분). 사용자 id 를 모르면(null) 이 상한은 적용하지 않는다.
 *       창이 지난 항목은 표가 커질 때 치운다(사용자 수만큼만 — 메모리 상한).</li>
 * </ul>
 */
final class InterpreterLimiter {

    /** 표 정리 기준(항목 수) — 이보다 크면 지난 창의 항목을 지운다. */
    static final int SWEEP_ABOVE = 1024;

    private final Semaphore slots;
    private final int perUserPerMinute;
    private final Clock clock;
    private final ConcurrentHashMap<Long, long[]> windows = new ConcurrentHashMap<>();   // user → {minute, count}

    InterpreterLimiter(int maxConcurrent, int perUserPerMinute, Clock clock) {
        if (maxConcurrent < 1 || perUserPerMinute < 1) {
            throw new IllegalArgumentException("limits must be >= 1: concurrent=" + maxConcurrent
                    + ", perUserPerMinute=" + perUserPerMinute);
        }
        this.slots = new Semaphore(maxConcurrent);
        this.perUserPerMinute = perUserPerMinute;
        this.clock = clock;
    }

    /**
     * 자리를 얻으면 true — 그때만 {@link #release()} 를 부른다. 자리 없음·사용자 상한 초과면 false(아무것도 잡지 않음).
     * 자리를 먼저 본다: 동시 수 포화로 거절된 요청은 사용자 quota 를 쓰지 않는다. quota 는 허용된 호출만 센다.
     */
    boolean tryAcquire(Long caller) {
        if (!slots.tryAcquire()) {
            return false;
        }
        if (caller != null && !countWithinLimit(caller)) {
            slots.release();
            return false;
        }
        return true;
    }

    void release() {
        slots.release();
    }

    /** 이번 분의 호출 수가 상한 아래면 하나 세고 true. 판정과 증가를 compute 안에서 한 번에(경계에서 과잉 거절·과잉 허용 없음). */
    private boolean countWithinLimit(long caller) {
        long minute = clock.millis() / 60_000;
        boolean[] allowed = new boolean[1];
        windows.compute(caller, (k, v) -> {
            if (v == null || v[0] != minute) {
                allowed[0] = true;
                return new long[] {minute, 1};
            }
            if (v[1] < perUserPerMinute) {
                allowed[0] = true;
                v[1]++;
            }
            return v;
        });
        if (windows.size() > SWEEP_ABOVE) {
            windows.entrySet().removeIf(e -> e.getValue()[0] != minute);
        }
        return allowed[0];
    }
}
