package com.spatialcam.server.search;

import java.time.Duration;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * LLM 연결 유지(사용자 결정 12-04): OkHttp 는 5분 쉰 연결을 닫는다 → 오래 검색이 없다가 오는 첫 검색이 연결 수립 비용으로 2 s 상한을
 * 넘을 수 있다. 주기마다 모델 목록 GET(warm-up 과 같은 호출, 토큰 0)으로 연결을 연 채로 둔다. 실패는 DEBUG 만(검색과 무관).
 * interpreter=llm 이고 키가 있을 때만 만든다({@link QueryInterpreterConfig}). 종료 시 스케줄러를 닫는다.
 */
final class InterpreterKeepAlive implements AutoCloseable {

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(InterpreterKeepAlive.class);

    static final Duration MIN = Duration.ofSeconds(30);
    static final Duration MAX = Duration.ofMinutes(4);

    private final ScheduledExecutorService scheduler;

    /** @param ping 주기마다 부를 호출(운영은 {@link ClaudeQueryInterpreter#keepAlive}) */
    InterpreterKeepAlive(Runnable ping, Duration every) {
        scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "llm-keepalive");
            t.setDaemon(true);
            return t;
        });
        long ms = every.toMillis();
        // 한 번의 실패가 Error 여도 다음 주기는 돈다 — 던지면 ScheduledExecutor 가 이후 실행을 조용히 멈춘다(검토 nit)
        scheduler.scheduleWithFixedDelay(() -> {
            try {
                ping.run();
            } catch (VirtualMachineError e) {
                throw e;   // 메모리 부족 등은 삼키지 않는다
            } catch (Throwable t) {
                // 질의·응답 본문은 이 호출에 없다(모델 목록 GET) — 예외 문자열을 남겨도 된다
                log.warn("search interpreter keep-alive failed: {}", t.toString());
            }
        }, ms, ms, TimeUnit.MILLISECONDS);
    }

    /** 0 = 끔, 그 밖은 [30 s, 4 min] (연결이 닫히는 5분보다 짧게). */
    static Duration checked(Duration every) {
        if (every == null || every.isNegative() || (!every.isZero() && (every.compareTo(MIN) < 0 || every.compareTo(MAX) > 0))) {
            throw new IllegalArgumentException("spatialcam.search.llm.keep-alive must be 0 (off) or between 30s and 4m: " + every);
        }
        return every;
    }

    @Override
    public void close() {
        scheduler.shutdownNow();
    }
}
