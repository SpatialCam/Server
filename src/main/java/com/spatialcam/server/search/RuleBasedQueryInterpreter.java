package com.spatialcam.server.search;

import org.springframework.stereotype.Component;

/**
 * 규칙 파서({@link QueryParser})를 {@link QueryInterpreter} 로 쓰는 어댑터 — 운영의 유일한 해석기. QueryParser 는 순수 규칙 엔진으로
 * 남겨 둔다: 테스트·다른 클래스의 참조(KST, normalize, mentions)가 그대로이고, 나중의 LLM 해석기가 이름 위치 찾기 등에 재사용할 수 있다.
 * 결정적이다(같은 ctx → 같은 결과), 예외를 던지지 않는다.
 */
@Component
public class RuleBasedQueryInterpreter implements QueryInterpreter {

    private final QueryParser parser;

    public RuleBasedQueryInterpreter(QueryParser parser) {
        this.parser = parser;
    }

    @Override
    public Interpretation interpret(QueryContext ctx) {
        return Interpretation.rule(parser.parse(ctx.query(), ctx.reference(), ctx.names()));
    }
}
