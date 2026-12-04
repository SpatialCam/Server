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

    static final Duration MIN = Duration.ofSeconds(30);
    static final Duration MAX = Duration.ofMinutes(4);

    private final ScheduledExecutorService scheduler;

    InterpreterKeepAlive(ClaudeQueryInterpreter interpreter, Duration every) {
        scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "llm-keepalive");
            t.setDaemon(true);
            return t;
        });
        long ms = every.toMillis();
        scheduler.scheduleWithFixedDelay(interpreter::keepAlive, ms, ms, TimeUnit.MILLISECONDS);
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
