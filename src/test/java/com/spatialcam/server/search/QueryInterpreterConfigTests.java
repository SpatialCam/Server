package com.spatialcam.server.search;

import static org.assertj.core.api.Assertions.assertThat;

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

    @Test
    void llmWithoutAKeyStaysRuleBased() {
        runner.withPropertyValues("spatialcam.search.interpreter=llm", "spatialcam.search.llm.api-key=")
                .run(ctx -> assertThat(ctx.getBean(QueryInterpreter.class)).isInstanceOf(RuleBasedQueryInterpreter.class));
    }
}
