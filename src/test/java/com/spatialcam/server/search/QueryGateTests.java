package com.spatialcam.server.search;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

/** 질의 임베딩 bulkhead(6-4 k6 후속) — 자리 수·대기·반납·거절 로그. */
class QueryGateTests {

    final ListAppender<ILoggingEvent> logs = new ListAppender<>();
    final Logger logger = (Logger) LoggerFactory.getLogger(QueryGate.class);

    @BeforeEach
    void attach() {
        logs.start();
        logger.addAppender(logs);
    }

    @AfterEach
    void detach() {
        logger.detachAppender(logs);
    }

    @Test
    void theRequestPastTheLimitIsRefusedAtOnceAndASlotFreesItAgain() {
        QueryGate gate = new QueryGate(2, Duration.ZERO);
        QueryGate.Permit a = gate.enter();
        QueryGate.Permit b = gate.enter();

        long t0 = System.nanoTime();
        assertThatThrownBy(gate::enter).isInstanceOfSatisfying(SearchUnavailableException.class,
                e -> assertThat(e.kind()).isEqualTo(SearchUnavailableException.Kind.BUSY));
        assertThat(Duration.ofNanos(System.nanoTime() - t0)).isLessThan(Duration.ofMillis(500));   // 즉시(여유는 느린 CI 몫)
        assertThat(gate.refused()).isEqualTo(1);

        a.close();
        try (QueryGate.Permit c = gate.enter()) {
            assertThat(gate.available()).isZero();
        }
        b.close();
        assertThat(gate.available()).isEqualTo(2);
    }

    @Test
    void aFullGateWaitsUpToTheWaitAndTakesASlotThatFreesInTime() throws Exception {
        QueryGate gate = new QueryGate(1, Duration.ofMillis(300));
        QueryGate.Permit held = gate.enter();

        long t0 = System.nanoTime();
        assertThatThrownBy(gate::enter).isInstanceOf(SearchUnavailableException.class);
        assertThat(Duration.ofNanos(System.nanoTime() - t0)).isGreaterThanOrEqualTo(Duration.ofMillis(250));

        CompletableFuture<Void> releaser = CompletableFuture.runAsync(() -> {
            sleep(50);
            held.close();
        });
        try (QueryGate.Permit p = gate.enter()) {   // 50 ms 뒤 빈 자리를 300 ms 안에 잡는다
            assertThat(p).isNotNull();
        }
        releaser.get(5, TimeUnit.SECONDS);
        assertThat(gate.refused()).isEqualTo(1);
    }

    @Test
    void closingTwiceReturnsTheSlotOnce() {
        QueryGate gate = new QueryGate(1, Duration.ZERO);
        QueryGate.Permit p = gate.enter();
        p.close();
        p.close();
        assertThat(gate.available()).isEqualTo(1);
    }

    @Test
    void anInterruptedWaitIsRefusedAndKeepsTheInterruptFlag() {
        QueryGate gate = new QueryGate(1, Duration.ofSeconds(5));
        try (QueryGate.Permit held = gate.enter()) {
            Thread.currentThread().interrupt();
            long t0 = System.nanoTime();
            assertThatThrownBy(gate::enter).isInstanceOf(SearchUnavailableException.class);
            assertThat(Thread.interrupted()).isTrue();   // 확인하며 지운다
            assertThat(Duration.ofNanos(System.nanoTime() - t0)).isLessThan(Duration.ofSeconds(1));
        }
    }

    @Test
    void refusalsAreLoggedAtOnceAndThenOncePerMinute() {
        AtomicLong now = new AtomicLong(1_000);
        QueryGate gate = new QueryGate(1, Duration.ZERO, now::get);
        try (QueryGate.Permit held = gate.enter()) {
            refuse(gate, 3);
            assertThat(logs.list).hasSize(1);
            assertThat(logs.list.get(0).getLevel()).isEqualTo(Level.WARN);
            assertThat(logs.list.get(0).getFormattedMessage()).contains("refused 1 searches", "(1 total)", "all 1 query");

            now.addAndGet(TimeUnit.SECONDS.toNanos(59));
            refuse(gate, 1);
            assertThat(logs.list).hasSize(1);

            now.addAndGet(TimeUnit.SECONDS.toNanos(2));
            refuse(gate, 1);
            assertThat(logs.list).hasSize(2);
            assertThat(logs.list.get(1).getFormattedMessage()).contains("refused 4 searches", "(5 total)");
        }
    }

    /** 여러 스레드가 동시에 드나들어도 동시 보유 ≤ limit, 끝나면 자리가 모두 돌아온다(누수·이중 반납 없음). */
    @Test
    void concurrentUseNeverHoldsMoreThanTheLimitAndReturnsEverySlot() throws Exception {
        int limit = 3;
        QueryGate gate = new QueryGate(limit, Duration.ofMillis(1));
        java.util.concurrent.atomic.AtomicInteger holding = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.atomic.AtomicInteger peak = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.atomic.AtomicInteger entered = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.ExecutorService threads = java.util.concurrent.Executors.newFixedThreadPool(16);
        java.util.concurrent.CountDownLatch start = new java.util.concurrent.CountDownLatch(1);
        try {
            List<java.util.concurrent.Future<?>> runs = new java.util.ArrayList<>();
            for (int t = 0; t < 16; t++) {
                runs.add(threads.submit(() -> {
                    start.await();
                    for (int i = 0; i < 300; i++) {
                        try (QueryGate.Permit p = gate.enter()) {
                            int now = holding.incrementAndGet();
                            peak.accumulateAndGet(now, Math::max);
                            entered.incrementAndGet();
                            Thread.onSpinWait();
                            holding.decrementAndGet();
                            if (i % 7 == 0) {
                                p.close();   // 블록 안에서 먼저 닫아도 try 끝의 close 와 합쳐 한 번만 반납
                            }
                        } catch (SearchUnavailableException busy) {
                            // 거절도 정상 경로
                        }
                    }
                    return null;
                }));
            }
            start.countDown();
            for (java.util.concurrent.Future<?> r : runs) {
                r.get(30, TimeUnit.SECONDS);
            }
        } finally {
            threads.shutdownNow();
        }
        assertThat(peak.get()).isBetween(1, limit);
        assertThat(entered.get() + gate.refused()).isEqualTo(16L * 300);
        assertThat(gate.available()).isEqualTo(limit);
    }

    @Test
    void invalidSettingsAreRejected() {
        assertThatThrownBy(() -> new QueryGate(0, Duration.ZERO)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new QueryGate(1, Duration.ofMillis(-1))).isInstanceOf(IllegalArgumentException.class);
    }

    private static void refuse(QueryGate gate, int times) {
        for (int i = 0; i < times; i++) {
            assertThatThrownBy(gate::enter).isInstanceOf(SearchUnavailableException.class);
        }
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
