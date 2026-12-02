package com.spatialcam.server.search;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;

import org.junit.jupiter.api.Test;

/** 규칙 해석기의 계약 + 규칙만의 성질: 결정적(같은 ctx → 같은 결과), 출처 RULE, 기준 시각은 ctx 의 것(파서의 시계가 아님). */
class RuleBasedQueryInterpreterContractTests extends QueryInterpreterContract {

    private final RuleBasedQueryInterpreter rule = new RuleBasedQueryInterpreter(new QueryParser());

    @Override
    QueryInterpreter interpreter() {
        return rule;
    }

    @Test
    void sameContextSameResultFromTheRuleSource() {
        for (Instant reference : REFERENCES) {
            for (String q : CORPUS) {
                QueryContext ctx = new QueryContext(q, reference, NAMES);
                Interpretation first = rule.interpret(ctx);
                assertThat(rule.interpret(ctx)).as(q).isEqualTo(first);
                assertThat(first.source()).isEqualTo(Interpretation.Source.RULE);
                assertThat(first.fallbackReason()).isNull();
            }
        }
    }

    /** "어제" 는 ctx.reference 기준 — 운영에서 서비스가 넘긴 "지금" 과 평가의 referenceTime 이 같은 경로를 탄다. */
    @Test
    void relativeDatesUseTheContextReference() {
        Instant reference = REFERENCES.get(0);   // 2026-11-25 21:00 KST
        ParsedQuery parsed = rule.interpret(new QueryContext("어제", reference, NAMES)).parsed();
        assertThat(parsed.fromKst()).hasToString("2026-11-24T00:00+09:00");
        assertThat(parsed).isEqualTo(new QueryParser().parse("어제", reference, NAMES));
    }
}
