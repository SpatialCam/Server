package com.spatialcam.server.search;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

/** spatialcam.search.interpreter 스위치: 기본·rule = 규칙만, llm + 키 = Fallback 우선 빈, llm + 키 없음 = 규칙. */
class QueryInterpreterConfigTests {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withBean(QueryParser.class)
            .withBean(RuleBasedQueryInterpreter.class)
            .withUserConfiguration(QueryInterpreterConfig.class);

    @Test
    void ruleByDefault() {
        runner.run(ctx -> assertThat(ctx.getBean(QueryInterpreter.class)).isInstanceOf(RuleBasedQueryInterpreter.class));
        runner.withPropertyValues("spatialcam.search.interpreter=rule", "spatialcam.search.llm.api-key=k")
                .run(ctx -> assertThat(ctx.getBean(QueryInterpreter.class)).isInstanceOf(RuleBasedQueryInterpreter.class));
    }

    @Test
    void llmWithAKeyWrapsClaudeInTheFallback() {
        runner.withPropertyValues("spatialcam.search.interpreter=llm", "spatialcam.search.llm.api-key=test-key-not-real",
                        "spatialcam.search.llm.base-url=http://127.0.0.1:9")
                .run(ctx -> assertThat(ctx.getBean(QueryInterpreter.class)).isInstanceOf(FallbackQueryInterpreter.class));
    }

    /** 설정 검증(검토 S-3): llm 일 때 timeout·effort·모델·상한이 틀리면 기동 실패 — 키가 없어도. */
    @Test
    void invalidLlmSettingsFailStartup() {
        for (String bad : List.of("spatialcam.search.llm.timeout=0ms", "spatialcam.search.llm.timeout=6s",
                "spatialcam.search.llm.effort=max", "spatialcam.search.llm.effort=fast", "spatialcam.search.llm.model= ",
                "spatialcam.search.llm.max-concurrent=0", "spatialcam.search.llm.per-user-per-minute=0")) {
            runner.withPropertyValues("spatialcam.search.interpreter=llm", "spatialcam.search.llm.api-key=", bad)
                    .run(ctx -> assertThat(ctx).as(bad).hasFailed());
        }
        for (String bad : List.of("spatialcam.search.llm.keep-alive=10s", "spatialcam.search.llm.keep-alive=5m",
                "spatialcam.search.llm.keep-alive=-1m")) {
            runner.withPropertyValues("spatialcam.search.interpreter=llm", "spatialcam.search.llm.api-key=", bad)
                    .run(ctx -> assertThat(ctx).as(bad).hasFailed());
        }
        runner.withPropertyValues("spatialcam.search.interpreter=rule", "spatialcam.search.llm.timeout=0ms")
                .run(ctx -> assertThat(ctx).hasNotFailed());                    // rule 이면 보지 않는다
    }

    /** keep-alive 는 llm + 키일 때만 돈다(기본 4m), 0 이면 끔, 키가 없으면 만들지 않음. 종료 시 닫힌다. */
    @Test
    void keepAliveRunsOnlyWithAKeyAndCanBeTurnedOff() {
        String[] llm = {"spatialcam.search.interpreter=llm", "spatialcam.search.llm.api-key=test-key-not-real",
                "spatialcam.search.llm.base-url=http://127.0.0.1:9", "spatialcam.search.llm.warm-up=false"};
        runner.withPropertyValues(llm)
                .run(ctx -> assertThat(ctx.getBean("llmKeepAlive")).isInstanceOf(InterpreterKeepAlive.class));
        runner.withPropertyValues(llm).withPropertyValues("spatialcam.search.llm.keep-alive=0")
                .run(ctx -> assertThat(ctx.getBean("llmKeepAlive")).isNotInstanceOf(InterpreterKeepAlive.class));
        runner.withPropertyValues("spatialcam.search.interpreter=llm", "spatialcam.search.llm.api-key=")
                .run(ctx -> assertThat(ctx.getBean("llmKeepAlive")).isNotInstanceOf(InterpreterKeepAlive.class));
        runner.run(ctx -> assertThat(ctx).doesNotHaveBean("llmKeepAlive"));   // rule
    }

    @Test
    void llmWithoutAKeyStaysRuleBased() {
        runner.withPropertyValues("spatialcam.search.interpreter=llm", "spatialcam.search.llm.api-key=")
                .run(ctx -> assertThat(ctx.getBean(QueryInterpreter.class)).isInstanceOf(RuleBasedQueryInterpreter.class));
    }
}
