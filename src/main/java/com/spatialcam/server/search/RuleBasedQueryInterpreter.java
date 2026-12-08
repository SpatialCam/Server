package com.spatialcam.server.search;

import org.springframework.stereotype.Component;

/**
 * 규칙 파서({@link QueryParser})를 {@link QueryInterpreter} 로 쓰는 어댑터 — 운영의 유일한 해석기. QueryParser 는 순수 규칙 엔진으로
 * 남겨 둔다: 테스트·다른 클래스의 참조(KST, normalize, mentions)가 그대로이고, 나중의 LLM 해석기가 이름 위치 찾기 등에 재사용할 수 있다.
 * 결정적이다(같은 ctx → 같은 결과), 예외를 던지지 않는다. 시간·이름(QueryParser) 뒤에 종류·주체·위치 조건({@link ConditionWords},
 * 검색 조건 필터 12-08)을 남은 문장에서 뽑는다 — LLM 해석이 실패해도 같은 조건이 걸리게.
 */
@Component
public class RuleBasedQueryInterpreter implements QueryInterpreter {

    private final QueryParser parser;

    public RuleBasedQueryInterpreter(QueryParser parser) {
        this.parser = parser;
    }

    @Override
    public Interpretation interpret(QueryContext ctx) {
        return Interpretation.rule(ConditionWords.apply(parser.parse(ctx.query(), ctx.reference(), ctx.names()), ctx.query()));
    }
}
