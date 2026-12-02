package com.spatialcam.server.search;

import java.time.Duration;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 질의 임베딩 동시 상한(bulkhead, 6-4 k6 실측 후속). 의미 검색 한 건이 텍스트·CLIP 질의 임베딩을 하는 동안 자리 하나를 잡는다.
 *
 * <p>왜: 임베딩 서비스는 모델마다 lock 하나라 질의는 그 앞에 줄을 선다. 처리량보다 많이 들어오면 줄이 query-timeout(1.5 s)을
 * 넘어 503 이 나는데, 서버가 포기한 질의도 서비스는 끝까지 계산해 <b>성공 처리량이 무너진다</b>(노트북 ramp: 17 → 8 건/s).
 * 줄 길이를 여기서 막으면 넘친 요청은 서비스에 닿기 전에 빨리 503(+Retry-After)을 받고, 들어간 요청은 timeout 안에 끝난다.
 *
 * <ul>
 *   <li>자리가 없으면 {@code wait} 만큼만 기다린다(0 = 즉시). 짧은 대기는 동시에 누른 두세 명이 바로 거절되지 않게 하는 완충이다 —
 *       자리 하나가 비는 간격(≈ 1/처리량 ≈ 60 ms [실측-노트북])보다 길고, 대기 + 임베딩이 query-timeout 안에 들도록 짧게.</li>
 *   <li>거절은 {@link SearchUnavailableException.Kind#BUSY} — 응답은 기존 search-unavailable 과 같은 모양 + Retry-After.</li>
 *   <li>인덱싱 워커는 이 문을 지나지 않는다(별도 스레드·배치, 검색과 다른 timeout).</li>
 *   <li>로그: 첫 거절은 바로, 이후는 1분에 한 줄(그 사이 거절 수·누적). 질의 내용은 없다.</li>
 * </ul>
 */
final class QueryGate {

    private static final Logger log = LoggerFactory.getLogger(QueryGate.class);

    /** 거절 응답의 Retry-After(초). 자리는 수십 ms 단위로 비므로 1 s 면 충분하다. */
    static final long RETRY_AFTER_SECONDS = 1;
    /** 거절 요약 로그 간격. */
    static final long REPORT_INTERVAL_NANOS = TimeUnit.MINUTES.toNanos(1);

    private final int limit;
    private final long waitNanos;
    private final Semaphore permits;
    private final LongSupplier nanoClock;
    private final AtomicLong refused = new AtomicLong();
    private final AtomicLong unreported = new AtomicLong();
    private final AtomicLong nextReport;

    QueryGate(int limit, Duration wait) {
        this(limit, wait, System::nanoTime);
    }

    /** 시험용 — 로그 간격의 시계를 바꿔 끼운다. */
    QueryGate(int limit, Duration wait, LongSupplier nanoClock) {
        if (limit < 1) {
            throw new IllegalArgumentException("query concurrency must be >= 1, got " + limit);
        }
        if (wait == null || wait.isNegative()) {
            throw new IllegalArgumentException("query wait must be >= 0");
        }
        this.limit = limit;
        this.waitNanos = wait.toNanos();
        this.permits = new Semaphore(limit);
        this.nanoClock = nanoClock;
        this.nextReport = new AtomicLong(nanoClock.getAsLong());   // 첫 거절은 바로 남긴다
    }

    /**
     * 자리 하나 — try-with-resources 로 쓴다. 두 번 닫아도 한 번만 반납한다.
     *
     * @throws SearchUnavailableException(BUSY) wait 안에 자리가 나지 않음(또는 기다리다 interrupt)
     */
    Permit enter() {
        boolean ok;
        try {
            ok = waitNanos == 0 ? permits.tryAcquire() : permits.tryAcquire(waitNanos, TimeUnit.NANOSECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            ok = false;
        }
        if (!ok) {
            refuse();
            throw new SearchUnavailableException(SearchUnavailableException.Kind.BUSY, SearchService.UNAVAILABLE_DETAIL);
        }
        return new Permit();
    }

    /** 기동 뒤 거절 누적. */
    long refused() {
        return refused.get();
    }

    /** 지금 빈 자리 수(관찰·시험용). */
    int available() {
        return permits.availablePermits();
    }

    int limit() {
        return limit;
    }

    /**
     * 거절을 세고, 간격이 지났으면 CAS 를 이긴 스레드 하나만 요약을 남긴다. 구간 수를 먼저 비우고 누적을 그 뒤에 읽는다 — 각 스레드가
     * 누적을 먼저 올리므로 구간 수 ≤ 누적이 늘 지켜진다. 거절이 멈추면 마지막 구간은 다음 거절 때까지 보고되지 않는다(그때 "since the last
     * report" 로 합쳐 나온다) — 보고서 수치는 이 로그가 아니라 k6 의 busy503 을 쓴다.
     */
    private void refuse() {
        refused.incrementAndGet();
        unreported.incrementAndGet();
        long now = nanoClock.getAsLong();
        long due = nextReport.get();
        if (now - due >= 0 && nextReport.compareAndSet(due, now + REPORT_INTERVAL_NANOS)) {
            long count = unreported.getAndSet(0);
            log.warn("search busy: refused {} searches since the last report ({} total) — all {} query embedding slots were taken",
                    count, refused.get(), limit);
        }
    }

    final class Permit implements AutoCloseable {

        private final AtomicBoolean open = new AtomicBoolean(true);

        @Override
        public void close() {
            if (open.compareAndSet(true, false)) {
                permits.release();
            }
        }
    }
}
