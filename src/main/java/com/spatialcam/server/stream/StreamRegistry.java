package com.spatialcam.server.stream;

import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.MediaType;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * 열려 있는 SSE 연결의 목록과 전송. 연결은 사용자(users.id)별로 묶는다 — 신호는 카메라 주인에게만 가기 때문.
 *
 * <ul>
 *   <li><b>상한</b>: 사용자당·전체 동시 연결 수. 넘으면 {@link TooManyStreamsException}(→ 429).</li>
 *   <li><b>정리</b>: 완료·타임아웃·오류 콜백에서 즉시 제거. 브라우저가 말없이 사라진 연결은 다음 전송(하트비트 포함)이
 *       실패할 때 드러나 제거된다.</li>
 *   <li><b>전송 스레드 분리</b>: 모든 전송은 이 클래스의 작은 전용 풀에서 한다. 신호를 발행하는 쪽(gRPC 수신 스레드,
 *       트랜잭션 커밋 스레드, 스냅샷 업로더)은 대기열에 넣고 바로 돌아온다 — 느린 클라이언트의 소켓 쓰기가 엣지 수신이나
 *       커밋을 막지 않는다. 대기열이 넘치면 신호를 버린다: SSE 는 "바뀌었다" 신호일 뿐이고, 놓친 신호는 재연결 시
 *       목록 전체 재조회로 수렴하므로(Last-Event-ID 리플레이 없음) 버려도 정확성은 깨지지 않는다.</li>
 *   <li><b>순서</b>: 한 번에 넘긴 신호 묶음({@link #sendTo(long, List)})은 연결마다 <b>task 하나</b>로 차례로 보낸다 — 그 연결에서는
 *       넘긴 순서 그대로 도착한다. 따로 넘긴 묶음끼리는 스레드 둘이 나눠 처리하므로 순서를 보장하지 않는다(신호는 다시 조회하라는
 *       트리거라 어느 순서로 와도 클라이언트는 같은 상태로 수렴한다). 예전에는 신호마다 따로 넣어 한 묶음 안의 순서도 뒤바뀔 수
 *       있었다(StreamTests 간헐 실패의 원인).</li>
 * </ul>
 * 한계(정직하게): 전송 스레드가 둘이라 아주 느린 클라이언트 하나가 쓰기에서 막히면 그동안 다른 전송이 늦어질 수 있다.
 * 대시보드 규모(사용자당 연결 몇 개)에서는 문제되지 않고, 막힌 연결은 하트비트 실패로 결국 정리된다.
 */
@Slf4j
@Component
public class StreamRegistry {

    private final StreamProperties props;
    private final Map<Long, Set<SseEmitter>> byUser = new ConcurrentHashMap<>();
    private final AtomicInteger total = new AtomicInteger();
    private final ThreadPoolExecutor sender;
    /** 지표: 상한으로 거절한 연결 수, 대기열이 넘쳐 버린 신호 수(누적). */
    private final java.util.concurrent.atomic.AtomicLong refused = new java.util.concurrent.atomic.AtomicLong();
    private final java.util.concurrent.atomic.AtomicLong dropped = new java.util.concurrent.atomic.AtomicLong();

    public StreamRegistry(StreamProperties props, com.spatialcam.server.metrics.AppMetrics metrics) {
        this.props = props;
        AtomicInteger seq = new AtomicInteger();
        this.sender = new ThreadPoolExecutor(2, 2, 0L, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(props.sendQueue()),
                r -> {
                    Thread t = new Thread(r, "sse-sender-" + seq.incrementAndGet());
                    t.setDaemon(true);
                    return t;
                },
                (task, pool) -> {
                    dropped.incrementAndGet();
                    log.warn("sse send queue full - dropping a signal (clients converge on reconnect)");
                });
        // 긁을 때 읽는 값 — 메모리의 수만(사용자별 값은 내지 않는다)
        metrics.gauge("spatialcam.stream.connections", "Open dashboard SSE connections", total::get);
        metrics.gauge("spatialcam.stream.send.queue", "Signals waiting in the SSE send queue", () -> sender.getQueue().size());
        metrics.counterFunction("spatialcam.stream.refused", "SSE connections refused by the per-user or total limit", refused,
                java.util.concurrent.atomic.AtomicLong::get);
        metrics.counterFunction("spatialcam.stream.dropped", "SSE signals dropped because the send queue was full", dropped,
                java.util.concurrent.atomic.AtomicLong::get);
    }

    /**
     * 연결을 연다. 상한 확인과 등록을 한 번에 해야 동시에 들어온 요청들이 상한을 넘기지 않는다 — synchronized.
     * (연결 열기는 드문 일이라 전역 잠금의 비용은 무시할 수 있다)
     */
    synchronized SseEmitter open(long userId, Duration timeout) {
        Set<SseEmitter> mine = byUser.computeIfAbsent(userId, id -> ConcurrentHashMap.newKeySet());
        if (mine.size() >= props.maxPerUser() || total.get() >= props.maxTotal()) {
            if (mine.isEmpty()) {
                byUser.remove(userId, mine);
            }
            refused.incrementAndGet();
            throw new TooManyStreamsException();
        }
        SseEmitter emitter = new SseEmitter(timeout.toMillis());
        mine.add(emitter);
        total.incrementAndGet();
        emitter.onCompletion(() -> remove(userId, emitter));
        emitter.onTimeout(() -> {
            emitter.complete();   // 타임아웃이면 정상 종료로 닫는다 → 브라우저 EventSource 가 자동 재연결
            remove(userId, emitter);
        });
        emitter.onError(e -> remove(userId, emitter));
        return emitter;
    }

    /** 이름 붙은 신호 하나. */
    record Signal(String name, Object data) {
    }

    /** 그 사용자의 모든 연결에 이벤트 하나. 호출자 스레드는 막히지 않는다. */
    void sendTo(long userId, String name, Object data) {
        sendTo(userId, List.of(new Signal(name, data)));
    }

    /**
     * 그 사용자의 모든 연결에 신호 묶음을 <b>넘긴 순서대로</b> — 연결마다 task 하나에서 차례로 보낸다(클래스 설명의 순서 규칙).
     * 중간에 연결이 끊기면 그 연결의 나머지는 보내지 않는다.
     */
    void sendTo(long userId, List<Signal> signals) {
        for (SseEmitter emitter : byUser.getOrDefault(userId, Set.of())) {
            submit(() -> {
                for (Signal s : signals) {
                    if (!send(userId, emitter, SseEmitter.event().name(s.name()).data(s.data(), MediaType.APPLICATION_JSON))) {
                        return;
                    }
                }
            });
        }
    }

    /** 신호 처리(주인 조회 + 전송)를 전송 풀에서 — 발행 스레드가 DB 조회도 기다리지 않게. */
    void execute(Runnable task) {
        submit(task);
    }

    @Scheduled(initialDelayString = "${spatialcam.stream.heartbeat-ms:20000}",
               fixedRateString = "${spatialcam.stream.heartbeat-ms:20000}")
    public void heartbeat() {
        byUser.forEach((userId, emitters) -> emitters.forEach(emitter ->
                submit(() -> send(userId, emitter, SseEmitter.event().comment("ping")))));
    }

    int openCount() {
        return total.get();
    }

    /**
     * 그 사용자의 연결을 모두 정상 종료로 닫는다(자격 증명이 바뀜 — {@link StreamBroadcaster}). 목록에서 먼저 빼고 닫는다 —
     * 완료 콜백은 나중에 컨테이너 스레드에서 오므로, 그 사이 신호가 닫힌 연결로 가지 않게.
     *
     * @return 닫은 연결 수
     */
    int closeAll(long userId) {
        Set<SseEmitter> mine = byUser.get(userId);
        if (mine == null) {
            return 0;
        }
        int closed = 0;
        for (SseEmitter emitter : List.copyOf(mine)) {
            remove(userId, emitter);
            try {
                emitter.complete();
            } catch (RuntimeException ignored) {
                // 이미 끝난 연결
            }
            closed++;
        }
        return closed;
    }

    /** 종료 시 열린 연결을 닫는다 — 안 그러면 graceful shutdown 이 연결 수명(최대 30분)만큼 기다릴 수 있다. */
    @PreDestroy
    void shutdown() {
        byUser.values().forEach(emitters -> List.copyOf(emitters).forEach(SseEmitter::complete));
        sender.shutdownNow();
    }

    /** @return 보냈으면 true, 연결이 끊겨 제거했으면 false */
    private boolean send(long userId, SseEmitter emitter, SseEmitter.SseEventBuilder event) {
        try {
            emitter.send(event);
            return true;
        } catch (IOException | IllegalStateException e) {
            // 브라우저가 떠났거나 이미 닫힌 연결 — 제거. completeWithError 는 onError 콜백도 부른다
            remove(userId, emitter);
            try {
                emitter.completeWithError(e);
            } catch (RuntimeException ignored) {
                // 이미 완료된 emitter
            }
            return false;
        }
    }

    private void submit(Runnable task) {
        try {
            sender.execute(task);
        } catch (RejectedExecutionException e) {
            // 종료 중 — 버린다
        }
    }

    /**
     * open 과 같은 잠금: 안 그러면 "빈 집합을 맵에서 지움" 과 "open 이 그 집합에 추가" 가 엇갈려, 새 연결이 맵에서
     * 떨어진 집합에 들어가 신호를 영영 못 받을 수 있다.
     */
    private synchronized void remove(long userId, SseEmitter emitter) {
        Set<SseEmitter> mine = byUser.get(userId);
        if (mine != null && mine.remove(emitter)) {
            total.decrementAndGet();
            if (mine.isEmpty()) {
                byUser.remove(userId, mine);
            }
        }
    }

    /** 동시 연결 상한 초과 (→ 429). */
    static final class TooManyStreamsException extends RuntimeException {
        TooManyStreamsException() {
            super("too many open streams", null, false, false);
        }
    }
}
