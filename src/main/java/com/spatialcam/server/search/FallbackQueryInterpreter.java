package com.spatialcam.server.search;

import java.util.concurrent.atomic.AtomicLong;

import java.time.Clock;

import java.net.SocketTimeoutException;
import java.net.http.HttpTimeoutException;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * primary 해석기(나중의 LLM)를 감싸는 데코레이터: primary 가 예외를 던지거나 결과가 불변식({@link InterpretationValidator})을 어기면
 * fallback(규칙 해석기)의 결과를 {@link Interpretation.Source#FALLBACK}(사유)로 돌려준다 — 검색은 primary 장애와 무관하게 결정적인 규칙
 * 해석으로 계속된다(REQ-03 시간 조건 해석 보장, 성능·가용성을 외부 서비스와 분리).
 *
 * <ul>
 *   <li>통과한 primary 결과는 정규화(V3·V5·V8)를 적용해 출처 그대로 돌려준다. V8 이 고친 것이 있으면 INFO 한 줄
 *       {@code query interpreter normalized: source=… kinds=… restored=… filler=… cleared=…}(개수만) — LLM 지침 위반 비율을
 *       서버 로그에서 센다(재검토 N2). 분모는 검색 로그의 {@code interpreter=llm}.</li>
 *   <li>timeout 은 primary 가 자기 I/O 에 걸고(동기 호출), 여기서는 예외를 TIMEOUT / ERROR 로 <b>분류만</b> 한다.</li>
 *   <li>primary 가 null 을 돌려주거나 검증기가 그 결과에서 던지면 INVALID 로 본다 — 검색을 500 으로 만들지 않는다.</li>
 *   <li>fallback 결과도 검사한다 — 어기면(규칙 버그) 규칙 id 만 WARN 하고 그대로 쓴다(더 물러설 곳이 없고, 지금보다 나빠지지 않게).
 *       WARN 은 fallback 결과가 다시 통과할 때까지 1회.</li>
 *   <li>로그: 연속 실패의 첫 번째만 WARN(사유·예외 클래스 또는 규칙 id), 회복 시 INFO 1회(횟수) — SearchService 의 CLIP 실패와 같은
 *       방식. 질의·이름·예외 메시지(원문이 들어갈 수 있다)는 남기지 않는다(12절).</li>
 *   <li>조립: {@link QueryInterpreterConfig}(interpreter=llm + 키) 만 만든다.</li>
 *   <li>{@link QueryContext#remote()} 가 false 면 primary 를 부르지 않고 규칙 결과를 {@link Interpretation.Source#RULE} 로 — 실패가 아니라
 *       정책이다(카메라 없는 사용자, 검토 S-5). 연속 실패 수에 넣지 않는다.</li>
 *   <li>상한({@link InterpreterLimiter}, 선택)을 넘으면 기다리지 않고 규칙으로 — 사유 BUSY. 장애가 아니므로 연속 실패 수에 넣지 않는다
 *       (WARN 은 분당 1회).</li>
 * </ul>
 */
public class FallbackQueryInterpreter implements QueryInterpreter {

    private static final Logger log = LoggerFactory.getLogger(FallbackQueryInterpreter.class);
    static final int MAX_CAUSE_DEPTH = 16;
    static final long BUSY_WARN_INTERVAL_MS = 60_000;

    private final QueryInterpreter primary;
    private final QueryInterpreter fallback;
    private final InterpretationValidator validator;
    private final InterpreterLimiter limiter;
    private final AtomicInteger failures = new AtomicInteger();
    /** BUSY WARN 을 마지막으로 남긴 시각(ms) — 분당 1회(성공이 끼어도 되풀이되지 않게). */
    private final AtomicLong lastBusyWarnMs = new AtomicLong(Long.MIN_VALUE);
    private final Clock clock;
    /** fallback 결과가 불변식을 어긴다는 WARN 을 이미 남겼나 — 규칙 버그는 같은 질의마다 되풀이되므로 fallback 이 다시 통과할 때까지 1회. */
    private final AtomicBoolean brokenFallbackWarned = new AtomicBoolean();

    public FallbackQueryInterpreter(QueryInterpreter primary, QueryInterpreter fallback, InterpretationValidator validator) {
        this(primary, fallback, validator, null);
    }

    /** @param limiter 외부 호출 상한, null = 상한 없음 */
    FallbackQueryInterpreter(QueryInterpreter primary, QueryInterpreter fallback, InterpretationValidator validator,
                             InterpreterLimiter limiter) {
        this.primary = primary;
        this.fallback = fallback;
        this.validator = validator;
        this.limiter = limiter;
        this.clock = Clock.systemUTC();
    }

    FallbackQueryInterpreter(QueryInterpreter primary, QueryInterpreter fallback, InterpretationValidator validator,
                             InterpreterLimiter limiter, Clock clock) {
        this.primary = primary;
        this.fallback = fallback;
        this.validator = validator;
        this.limiter = limiter;
        this.clock = clock;
    }

    @Override
    public Interpretation interpret(QueryContext ctx) {
        if (!ctx.remote()) {
            return checkedFallback(ctx, Interpretation.Source.RULE, null);
        }
        if (limiter != null && !limiter.tryAcquire(ctx.caller())) {
            long now = clock.millis();
            long last = lastBusyWarnMs.get();
            if ((last == Long.MIN_VALUE || now - last >= BUSY_WARN_INTERVAL_MS) && lastBusyWarnMs.compareAndSet(last, now)) {
                log.warn("query interpreter is busy (concurrency or per-user limit) - using the rule parser");
            }
            return checkedFallback(ctx, Interpretation.Source.FALLBACK, Interpretation.FallbackReason.BUSY);
        }
        Interpretation result;
        try {
            result = primary.interpret(ctx);
        } catch (RuntimeException e) {
            Interpretation.FallbackReason reason = isTimeout(e) ? Interpretation.FallbackReason.TIMEOUT
                    : Interpretation.FallbackReason.ERROR;
            return fallBack(ctx, reason, e.getClass().getSimpleName());
        } finally {
            if (limiter != null) {
                limiter.release();
            }
        }
        if (result == null) {   // 계약 위반 — 검색을 500 으로 만들지 않고 쓸 수 없는 결과로 본다
            return fallBack(ctx, Interpretation.FallbackReason.INVALID, "null");
        }
        InterpretationValidator.Result checked;
        try {
            checked = validator.validate(ctx, result);
        } catch (RuntimeException e) {   // 검사도 못 할 결과 = 쓸 수 없는 결과
            return fallBack(ctx, Interpretation.FallbackReason.INVALID, e.getClass().getSimpleName());
        }
        if (!checked.valid()) {
            return fallBack(ctx, Interpretation.FallbackReason.INVALID, checked.violations().toString());
        }
        int n = failures.getAndSet(0);
        if (n > 0) {
            log.info("query interpreter recovered after {} fallbacks", n);
        }
        if (checked.dropped() > 0) {   // 어휘 밖 조건 값(V7) — 개수만, 값은 남기지 않는다
            log.info("query interpreter: dropped {} condition values outside the vocabulary", checked.dropped());
        }
        InterpretationValidator.Normalization n8 = checked.normalization();
        if (n8.total() > 0) {   // V8 로 고친 primary 결과(지침 위반) — 개수만, 낱말·질의는 남기지 않는다(재검토 N2)
            log.info("query interpreter normalized: source={} kinds={} restored={} filler={} cleared={}",
                    result.source(), n8.kinds(), n8.restored(), n8.filler(), n8.cleared());
        }
        return new Interpretation(checked.normalized(), result.source(), result.fallbackReason());
    }

    private Interpretation fallBack(QueryContext ctx, Interpretation.FallbackReason reason, String detail) {
        if (failures.getAndIncrement() == 0) {
            log.warn("query interpreter fell back to the rule parser: {} ({})", reason, detail);
        }
        return checkedFallback(ctx, Interpretation.Source.FALLBACK, reason);
    }

    /** 규칙 결과를 검사·정규화해 주어진 출처로. source 가 FALLBACK 일 때만 reason 이 있다. */
    private Interpretation checkedFallback(QueryContext ctx, Interpretation.Source source,
                                           Interpretation.FallbackReason reason) {
        Interpretation f = fallback.interpret(ctx);
        InterpretationValidator.Result checked;
        try {
            checked = validator.validate(ctx, f);
        } catch (RuntimeException e) {
            checked = null;
            if (brokenFallbackWarned.compareAndSet(false, true)) {
                log.warn("fallback interpretation could not be validated ({}) - used as is", e.getClass().getSimpleName());
            }
        }
        if (checked == null || !checked.valid()) {
            if (checked != null && brokenFallbackWarned.compareAndSet(false, true)) {
                log.warn("fallback interpretation breaks {} - used as is", checked.violations());
            }
            return new Interpretation(f.parsed(), source, reason);
        }
        brokenFallbackWarned.set(false);
        return new Interpretation(checked.normalized(), source, reason);
    }

    /**
     * 원인 사슬에 timeout 계열 예외가 있는가(HTTP 클라이언트·소켓·Future). 사슬은 {@value #MAX_CAUSE_DEPTH} 단계까지만 본다(순환·
     * 비정상적으로 긴 사슬 방어).
     * <p><b>LLM 구현 시 주의</b>: {@link RagHttp} 는 ResourceAccessException 을 원인 없이 {@link RagDependencyException}(Reason.IO)
     * 으로 바꾼다 — 그대로 쓰면 timeout 이 모두 ERROR 로 분류된다. LLM 구현은 원인을 보존하거나, Reason 에 timeout 을 따로 두고
     * 여기서 그것으로 분류할 것.
     */
    static boolean isTimeout(Throwable e) {
        Throwable t = e;
        for (int depth = 0; t != null && depth < MAX_CAUSE_DEPTH; depth++, t = t.getCause() == t ? null : t.getCause()) {
            if (t instanceof HttpTimeoutException || t instanceof SocketTimeoutException || t instanceof TimeoutException) {
                return true;
            }
        }
        return false;
    }

    QueryInterpreter primary() {
        return primary;
    }

    /** 연속 fallback 수(테스트·관찰용). */
    int consecutiveFallbacks() {
        return failures.get();
    }
}
