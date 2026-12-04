package com.spatialcam.server.search;

import java.time.Duration;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.convert.DurationStyle;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;

import com.anthropic.client.AnthropicClient;
import com.anthropic.client.okhttp.AnthropicOkHttpClient;

/**
 * 검색어 해석기 조립. 기본은 규칙 해석({@link RuleBasedQueryInterpreter}, 빈 하나 — 이 설정은 아무것도 만들지 않는다).
 * {@code spatialcam.search.interpreter=llm} 이면 {@code Fallback(Claude, 규칙, 검증기)} 를 우선 빈으로 만든다.
 *
 * <ul>
 *   <li>키({@code spatialcam.search.llm.api-key}, 환경변수 ANTHROPIC_API_KEY)가 없으면 llm 이라도 규칙 해석(WARN 1회) — 기동은 막지 않는다.
 *       키는 verify1204 는 .env, 운영은 SSM SecureString → 환경변수. 코드·이미지·로그에 넣지 않는다.</li>
 *   <li>SDK 자동 재시도 0(재시도는 지연만 늘린다 — 실패는 규칙으로), 요청 timeout 은 {@code spatialcam.search.llm.timeout}.</li>
 *   <li>개인정보: 켜면 검색어 원문과 등록 이름 목록이 Anthropic API 로 나간다(사용자 결정 12-04 — 이름 원문 전송).</li>
 * </ul>
 */
@Configuration
public class QueryInterpreterConfig {

    private static final Logger log = LoggerFactory.getLogger(QueryInterpreterConfig.class);

    @Bean
    @Primary
    @ConditionalOnProperty(name = "spatialcam.search.interpreter", havingValue = "llm")
    QueryInterpreter llmQueryInterpreter(RuleBasedQueryInterpreter rule,
                                         @Value("${spatialcam.search.llm.api-key:}") String apiKey,
                                         @Value("${spatialcam.search.llm.base-url:}") String baseUrl,
                                         @Value("${spatialcam.search.llm.model:claude-haiku-5-5}") String model,
                                         @Value("${spatialcam.search.llm.effort:low}") String effort,
                                         @Value("${spatialcam.search.llm.timeout:1500ms}") String timeout) {
        // 문자열로 받아 직접 읽는다: "1500ms"·"2s"·"PT1.5S" — 변환 서비스가 없는 컨텍스트에서도 같게
        return build(rule, apiKey, baseUrl, model, effort, DurationStyle.detectAndParse(timeout));
    }

    static QueryInterpreter build(RuleBasedQueryInterpreter rule, String apiKey, String baseUrl, String model,
                                  String effort, Duration timeout) {
        if (apiKey == null || apiKey.isBlank()) {
            log.warn("search interpreter: llm requested but no API key is configured -> rule-based interpretation");
            return rule;
        }
        // SDK 3.8 은 apiKey 를 정적 자격으로 보고 X-Api-Key 헤더가 없으면 "Authorization: Bearer" 로 싣는다. API 키의 표준
        // 인증 헤더(x-api-key)를 직접 넣는다 — 그러면 SDK 는 Authorization 을 더하지 않는다(시험이 둘 다 단언).
        AnthropicOkHttpClient.Builder client = AnthropicOkHttpClient.builder()
                .apiKey(apiKey)
                .putHeader("x-api-key", apiKey)
                .timeout(timeout)
                .maxRetries(0);
        if (baseUrl != null && !baseUrl.isBlank()) {
            client.baseUrl(baseUrl);   // 시험용 mock 서버
        }
        AnthropicClient built = client.build();
        log.info("search interpreter: llm (model={}, effort={}, timeout={}ms) with rule-based fallback", model, effort,
                timeout.toMillis());
        return new FallbackQueryInterpreter(new ClaudeQueryInterpreter(built, model, effort), rule,
                new InterpretationValidator());
    }
}
