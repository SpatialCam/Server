package com.spatialcam.server.search;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.net.SocketTimeoutException;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.TreeSet;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.web.client.ResourceAccessException;

/**
 * Fallback 데코레이터 — 가짜 LLM(이 테스트 소스에만 있는 스텁)이 정상·예외·timeout·불변식 위반을 낼 때 각각의 결과와 로그.
 * 운영에는 조립하지 않는다(빈 아님).
 */
@ExtendWith(OutputCaptureExtension.class)
class FallbackQueryInterpreterTests {

    private static final Instant REF = Instant.parse("2026-11-25T12:00:00Z");   // 수요일 21:00 KST
    private static final List<String> NAMES = List.of("엄마");
    private static final QueryContext CTX = new QueryContext("어제 엄마가 넘어진 영상", REF, NAMES);

    private final RuleBasedQueryInterpreter rule = new RuleBasedQueryInterpreter(new QueryParser());

    /** 가짜 LLM: ctx → 결과(또는 예외). */
    private static final class StubLlmQueryInterpreter implements QueryInterpreter {
        volatile Function<QueryContext, ParsedQuery> answer;

        StubLlmQueryInterpreter(Function<QueryContext, ParsedQuery> answer) {
            this.answer = answer;
        }

        @Override
        public Interpretation interpret(QueryContext ctx) {
            return new Interpretation(answer.apply(ctx), Interpretation.Source.LLM, null);
        }
    }

    private FallbackQueryInterpreter around(StubLlmQueryInterpreter llm) {
        return new FallbackQueryInterpreter(llm, rule, new InterpretationValidator());
    }

    private ParsedQuery ruleResult() {
        return rule.interpret(CTX).parsed();
    }

    /** 카메라 없는 사용자 등 remote=false: primary 를 부르지 않고 규칙 결과를 RULE 로(실패 아님, 검토 S-5). */
    @Test
    void remoteNotAllowedUsesTheRuleParserWithoutCallingPrimary() {
        java.util.concurrent.atomic.AtomicInteger calls = new java.util.concurrent.atomic.AtomicInteger();
        StubLlmQueryInterpreter llm = new StubLlmQueryInterpreter(c -> {
            calls.incrementAndGet();
            return ruleResult();
        });
        FallbackQueryInterpreter f = around(llm);

        Interpretation result = f.interpret(new QueryContext(CTX.query(), REF, NAMES, 1L, false));

        assertThat(result.label()).isEqualTo("rule");
        assertThat(result.parsed()).isEqualTo(ruleResult());
        assertThat(calls.get()).isZero();
        assertThat(f.consecutiveFallbacks()).isZero();
    }

    /** 상한(검토 S-2): 자리가 없으면 기다리지 않고 BUSY, 사용자별 분당 상한도 BUSY. 예외가 나도 자리는 돌려준다. */
    @Test
    void limitsAnswerBusyWithoutWaitingAndReleaseSlots() throws Exception {
        java.util.concurrent.CountDownLatch inside = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch leave = new java.util.concurrent.CountDownLatch(1);
        StubLlmQueryInterpreter llm = new StubLlmQueryInterpreter(c -> {
            if ("block".equals(c.query())) {
                inside.countDown();
                try {
                    leave.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            if ("boom".equals(c.query())) {
                throw new IllegalStateException("x");
            }
            return rule.interpret(c).parsed();
        });
        java.time.Clock clock = java.time.Clock.fixed(REF, java.time.ZoneOffset.UTC);
        FallbackQueryInterpreter f = new FallbackQueryInterpreter(llm, rule, new InterpretationValidator(),
                new InterpreterLimiter(1, 3, clock));

        Thread holder = new Thread(() -> f.interpret(new QueryContext("block", REF, NAMES, 1L, true)));
        holder.start();
        assertThat(inside.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
        assertThat(f.interpret(new QueryContext("엄마", REF, NAMES, 2L, true)).label()).isEqualTo("fallback(busy)");
        leave.countDown();
        holder.join(5000);

        assertThat(f.interpret(new QueryContext("boom", REF, NAMES, 2L, true)).label()).isEqualTo("fallback(error)");
        assertThat(f.interpret(new QueryContext("엄마", REF, NAMES, 2L, true)).label()).isEqualTo("llm");   // 자리 반환됨
        // 사용자 2: 동시 수 포화로 거절된 첫 요청은 quota 를 쓰지 않는다 → error 1 + llm 1 + llm 1 = 상한(3), 넷째부터 BUSY
        assertThat(f.interpret(new QueryContext("엄마", REF, NAMES, 2L, true)).label()).isEqualTo("llm");
        assertThat(f.interpret(new QueryContext("엄마", REF, NAMES, 2L, true)).label()).isEqualTo("fallback(busy)");
        assertThat(f.interpret(new QueryContext("엄마", REF, NAMES, 2L, true)).label()).isEqualTo("fallback(busy)");
        assertThat(f.interpret(new QueryContext("엄마", REF, NAMES, 3L, true)).label()).isEqualTo("llm");     // 다른 사용자
        assertThat(f.interpret(new QueryContext("엄마", REF, NAMES, null, true)).label()).isEqualTo("llm");   // 모르면 전체 상한만
    }

    /** BUSY WARN 은 분당 1회 — 사이에 성공이 끼어도 되풀이되지 않는다. */
    @Test
    void busyWarnsAtMostOncePerMinute(CapturedOutput output) {
        java.util.concurrent.atomic.AtomicLong now = new java.util.concurrent.atomic.AtomicLong(REF.toEpochMilli());
        java.time.Clock clock = new java.time.Clock() {
            @Override public java.time.ZoneId getZone() { return java.time.ZoneOffset.UTC; }
            @Override public java.time.Clock withZone(java.time.ZoneId zone) { return this; }
            @Override public Instant instant() { return Instant.ofEpochMilli(now.get()); }
        };
        StubLlmQueryInterpreter llm = new StubLlmQueryInterpreter(c -> rule.interpret(c).parsed());
        FallbackQueryInterpreter f = new FallbackQueryInterpreter(llm, rule, new InterpretationValidator(),
                new InterpreterLimiter(4, 1, clock), clock);

        for (long user = 10; user < 14; user++) {
            f.interpret(new QueryContext("엄마", REF, NAMES, user, true));                    // 사용자마다 첫 호출 성공
            assertThat(f.interpret(new QueryContext("엄마", REF, NAMES, user, true)).label()).isEqualTo("fallback(busy)");
            now.addAndGet(10_000);                                                         // 40 s 안
        }
        now.addAndGet(30_000);                                                             // 첫 WARN 뒤 70 s
        f.interpret(new QueryContext("엄마", REF, NAMES, 10L, true));                       // 새 분 — 성공
        f.interpret(new QueryContext("엄마", REF, NAMES, 10L, true));                       // BUSY

        assertThat(output.getOut().split("query interpreter is busy", -1)).hasSize(3);    // WARN 2회
    }

    @Test
    void aValidModelAnswerIsUsedAsIsAndNormalized() {
        ParsedQuery answer = new ParsedQuery(REF.minus(Duration.ofDays(1)), REF, null, " 넘어진 영상 ", List.of("엄마"));
        Interpretation result = around(new StubLlmQueryInterpreter(ctx -> answer)).interpret(CTX);
        assertThat(result.source()).isEqualTo(Interpretation.Source.LLM);
        assertThat(result.fallbackReason()).isNull();
        assertThat(result.parsed().text()).isEqualTo("넘어진 영상");
        assertThat(result.parsed().people()).containsExactly("엄마");
    }

    @Test
    void anErrorFallsBackToTheRuleParser() {
        Interpretation result = around(new StubLlmQueryInterpreter(ctx -> {
            throw new RagDependencyException("llm", "interpret", 503);
        })).interpret(CTX);
        assertThat(result.source()).isEqualTo(Interpretation.Source.FALLBACK);
        assertThat(result.fallbackReason()).isEqualTo(Interpretation.FallbackReason.ERROR);
        assertThat(result.parsed()).isEqualTo(ruleResult());
        assertThat(result.label()).isEqualTo("fallback(error)");
    }

    @Test
    void timeoutsAreClassifiedFromTheCauseChain() {
        for (RuntimeException timeout : List.of(
                new ResourceAccessException("read timed out", new SocketTimeoutException("x")),
                new RuntimeException(new HttpTimeoutException("x")),
                new IllegalStateException(new java.util.concurrent.TimeoutException()))) {
            Interpretation result = around(new StubLlmQueryInterpreter(ctx -> {
                throw timeout;
            })).interpret(CTX);
            assertThat(result.fallbackReason()).as(timeout.toString()).isEqualTo(Interpretation.FallbackReason.TIMEOUT);
            assertThat(result.parsed()).isEqualTo(ruleResult());
        }
    }

    @Test
    void invariantViolationsFallBackAsInvalid() {
        List<ParsedQuery> broken = List.of(
                new ParsedQuery(null, null, null, "넘어진 영상", List.of("할머니")),             // 지어낸 이름(V4)
                new ParsedQuery(REF, REF.minus(Duration.ofDays(1)), null, "넘어진 영상", List.of()),   // 뒤집힌 범위(V1)
                new ParsedQuery(null, null, new TreeSet<>(List.of(25)), "넘어진", List.of()),       // 범위 밖 시(V3)
                new ParsedQuery(null, null, null, "", List.of()));                               // 다 지움(V6)
        for (ParsedQuery answer : broken) {
            Interpretation result = around(new StubLlmQueryInterpreter(ctx -> answer)).interpret(CTX);
            assertThat(result.source()).as(answer.toString()).isEqualTo(Interpretation.Source.FALLBACK);
            assertThat(result.fallbackReason()).isEqualTo(Interpretation.FallbackReason.INVALID);
            assertThat(result.parsed()).isEqualTo(ruleResult());
        }
    }

    @Test
    void allDayHoursAreNormalizedNotRejected() {
        TreeSet<Integer> allDay = IntStream.range(0, 24).boxed().collect(Collectors.toCollection(TreeSet::new));
        Interpretation result = around(new StubLlmQueryInterpreter(
                ctx -> new ParsedQuery(null, null, allDay, "넘어진 영상", List.of()))).interpret(CTX);
        assertThat(result.source()).isEqualTo(Interpretation.Source.LLM);
        assertThat(result.parsed().hoursKst()).isNull();
    }

    /** 재검토 S1: null 은 계약 위반 — 검색을 500 으로 만들지 않고 INVALID 로 규칙 해석을 쓴다. */
    @Test
    void aNullAnswerFallsBackAsInvalid() {
        QueryInterpreter nullLlm = ctx -> null;
        Interpretation result = new FallbackQueryInterpreter(nullLlm, rule, new InterpretationValidator()).interpret(CTX);
        assertThat(result.source()).isEqualTo(Interpretation.Source.FALLBACK);
        assertThat(result.fallbackReason()).isEqualTo(Interpretation.FallbackReason.INVALID);
        assertThat(result.parsed()).isEqualTo(ruleResult());
    }

    /** 재검토 S1: primary 결과를 검사하다 검증기가 던져도 500 이 아니라 INVALID — 검사도 못 할 결과는 쓸 수 없는 결과다. */
    @Test
    void aValidatorFailureOnTheModelAnswerFallsBackAsInvalid() {
        InterpretationValidator real = new InterpretationValidator();
        InterpretationValidator validator = mock(InterpretationValidator.class);
        when(validator.validate(any(), any())).thenAnswer(inv -> {
            Interpretation i = inv.getArgument(1);
            if (i.source() == Interpretation.Source.LLM) {
                throw new IllegalStateException("boom");
            }
            return real.validate(inv.getArgument(0), i);
        });
        ParsedQuery answer = new ParsedQuery(null, null, null, "넘어진 영상", List.of());
        Interpretation result = new FallbackQueryInterpreter(new StubLlmQueryInterpreter(ctx -> answer), rule, validator)
                .interpret(CTX);
        assertThat(result.fallbackReason()).isEqualTo(Interpretation.FallbackReason.INVALID);
        assertThat(result.parsed()).isEqualTo(ruleResult());
    }

    /**
     * 재검토 S3: fallback(규칙) 결과가 불변식을 어기면(규칙 버그) 더 물러설 곳이 없으므로 그대로 쓴다 — WARN 은 규칙 id 만, fallback 이
     * 다시 통과할 때까지 1회(같은 질의마다 되풀이되는 버그로 로그가 넘치지 않게).
     */
    @Test
    void aBrokenFallbackIsUsedAsIsWithASingleWarning(CapturedOutput output) {
        ParsedQuery broken = new ParsedQuery(null, null, null, "넘어진 영상", List.of("할머니"));   // 등록 안 된 이름(V4)
        QueryInterpreter brokenRule = ctx -> Interpretation.rule(broken);
        QueryInterpreter failingLlm = ctx -> {
            throw new IllegalStateException("down");
        };
        FallbackQueryInterpreter fallback = new FallbackQueryInterpreter(failingLlm, brokenRule, new InterpretationValidator());
        for (int i = 0; i < 3; i++) {
            Interpretation result = fallback.interpret(CTX);
            assertThat(result.source()).isEqualTo(Interpretation.Source.FALLBACK);
            assertThat(result.fallbackReason()).isEqualTo(Interpretation.FallbackReason.ERROR);
            assertThat(result.parsed()).isEqualTo(broken);
        }
        String out = output.getOut() + output.getErr();
        assertThat(out.split("fallback interpretation breaks \\[V4_PEOPLE\\] - used as is", -1)).hasSize(2);
        assertThat(out).doesNotContain("할머니").doesNotContain("넘어진");
    }

    /**
     * 재검토 N2: V8 이 primary 결과를 고치면(LLM 지침 위반) 고정 문구 한 줄에 개수만 — 서버 로그를 grep 해 위반 비율을 센다. 질의·낱말은
     * 남기지 않는다. 지침대로인 답은 그 줄이 없다.
     */
    @Test
    void aModelAnswerFixedByV8IsLoggedAsCountsOnly(CapturedOutput output) {
        QueryContext ctx = new QueryContext("누가 들어와서 넘어진 영상", REF, NAMES);
        ParsedQuery fall = new ParsedQuery(null, null, null, "들어와서", List.of())
                .withConditions(List.of("FALL"), List.of(), List.of());
        StubLlmQueryInterpreter llm = new StubLlmQueryInterpreter(c -> fall);
        FallbackQueryInterpreter f = around(llm);

        assertThat(f.interpret(ctx).parsed()).isEqualTo(fall);
        assertThat(output.getOut() + output.getErr()).doesNotContain("query interpreter normalized");

        llm.answer = c -> fall.withConditions(List.of("TRANSIT", "FALL"), List.of(), List.of()).withText("누가");
        Interpretation result = f.interpret(ctx);

        assertThat(result.source()).isEqualTo(Interpretation.Source.LLM);
        assertThat(result.parsed()).isEqualTo(rule.interpret(ctx).parsed());
        String out = output.getOut() + output.getErr();
        assertThat(out.split("query interpreter normalized: source=LLM kinds=1 restored=1 filler=1 cleared=0", -1))
                .hasSize(2);
        assertThat(out).doesNotContain("들어와서").doesNotContain("누가").doesNotContain("넘어진");
    }

    /** 원인 사슬이 순환해도(자기 자신이 아닌 둘 사이) 끝난다 — 깊이 상한. */
    @Test
    void aCyclicCauseChainTerminates() {
        RuntimeException a = new RuntimeException("a");
        RuntimeException b = new RuntimeException("b", a);
        a.initCause(b);
        assertThat(FallbackQueryInterpreter.isTimeout(a)).isFalse();
    }

    /** 연속 실패는 첫 번째만 WARN, 회복 시 INFO 1회 — 로그에 질의·이름·예외 메시지가 없다. */
    @Test
    void consecutiveFallbacksWarnOnceAndRecoveryIsLoggedOnce(CapturedOutput output) {
        ParsedQuery good = new ParsedQuery(null, null, null, "넘어진 영상", List.of());
        StubLlmQueryInterpreter llm = new StubLlmQueryInterpreter(ctx -> {
            throw new IllegalStateException("엄마가 들어간 비밀 메시지");
        });
        FallbackQueryInterpreter fallback = around(llm);
        for (int i = 0; i < 3; i++) {
            fallback.interpret(CTX);
        }
        assertThat(fallback.consecutiveFallbacks()).isEqualTo(3);
        llm.answer = ctx -> good;
        assertThat(fallback.interpret(CTX).source()).isEqualTo(Interpretation.Source.LLM);
        fallback.interpret(CTX);

        assertThat(fallback.consecutiveFallbacks()).isZero();
        String out = output.getOut() + output.getErr();
        assertThat(out.split("query interpreter fell back", -1)).hasSize(2);
        assertThat(out).contains("ERROR (IllegalStateException)");
        assertThat(out.split("query interpreter recovered after 3 fallbacks", -1)).hasSize(2);
        assertThat(out).doesNotContain("비밀").doesNotContain("엄마").doesNotContain("넘어진");
    }
}
