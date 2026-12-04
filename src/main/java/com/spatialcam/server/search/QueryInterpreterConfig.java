package com.spatialcam.server.search;

import java.time.Clock;
import java.time.Duration;
import java.util.Set;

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
import com.anthropic.core.Timeout;

/**
 * 검색어 해석기 조립. 기본은 규칙 해석({@link RuleBasedQueryInterpreter}, 빈 하나 — 이 설정은 아무것도 만들지 않는다).
 * {@code spatialcam.search.interpreter=llm} 이면 {@code Fallback(Claude, 규칙, 검증기)} 를 우선 빈으로 만든다.
 *
 * <ul>
 *   <li>키({@code spatialcam.search.llm.api-key}, 환경변수 ANTHROPIC_API_KEY)가 없으면 llm 이라도 규칙 해석(WARN 1회) — 기동은 막지 않는다.
 *       키는 verify1204 는 .env, 운영은 SSM SecureString → 환경변수. 코드·이미지·로그에 넣지 않는다.</li>
 *   <li>SDK 자동 재시도 0(재시도는 지연만 늘린다 — 실패는 규칙으로), 요청 timeout 은 {@code spatialcam.search.llm.timeout}.</li>
 *   <li>개인정보: 켜면 검색어 원문과 등록 이름 목록이 Anthropic API 로 나간다(사용자 결정 12-04 — 이름 원문 전송). 카메라가 없는
 *       사용자는 부르지 않는다(SearchService).</li>
 *   <li>상한(검토 S-2): 동시 {@code spatialcam.search.llm.max-concurrent}(기본 4), 사용자별 분당
 *       {@code spatialcam.search.llm.per-user-per-minute}(기본 20). 넘으면 기다리지 않고 규칙(BUSY).</li>
 *   <li>설정 검증(검토 S-3): timeout 0 &lt; t ≤ 5 s, effort ∈ low|medium|high, 모델 id 비어 있지 않음, 상한 ≥ 1 — 어기면 기동 실패
 *       (llm 일 때만, 키가 없어도). xhigh·max 는 thinking 끔과 같이 쓸 수 없어 막는다.</li>
 * </ul>
 */
@Configuration
public class QueryInterpreterConfig {

    private static final Logger log = LoggerFactory.getLogger(QueryInterpreterConfig.class);

    @Bean
    @Primary
    @ConditionalOnProperty(name = "spatialcam.search.interpreter", havingValue = "llm")
    QueryInterpreter llmQueryInterpreter(RuleBasedQueryInterpreter rule, QueryParser parser,
                                         @Value("${spatialcam.search.llm.api-key:}") String apiKey,
                                         @Value("${spatialcam.search.llm.base-url:}") String baseUrl,
                                         @Value("${spatialcam.search.llm.model:claude-haiku-5-5}") String model,
                                         @Value("${spatialcam.search.llm.effort:low}") String effort,
                                         @Value("${spatialcam.search.llm.timeout:2000ms}") String timeout,
                                         @Value("${spatialcam.search.llm.max-concurrent:4}") int maxConcurrent,
                                         @Value("${spatialcam.search.llm.per-user-per-minute:20}") int perUserPerMinute,
                                         @Value("${spatialcam.search.llm.warm-up:true}") boolean warmUp) {
        // 문자열로 받아 직접 읽는다: "1500ms"·"2s"·"PT1.5S" — 변환 서비스가 없는 컨텍스트에서도 같게
        QueryInterpreter built = build(rule, parser, apiKey, baseUrl, model, effort, DurationStyle.detectAndParse(timeout),
                maxConcurrent, perUserPerMinute);
        if (warmUp && built instanceof FallbackQueryInterpreter f && f.primary() instanceof ClaudeQueryInterpreter c) {
            c.warmUp();
        }
        return built;
    }

    /** 연결 유지(키가 있어 Claude 해석기가 조립됐고 주기가 0 이 아닐 때만). 범위가 틀리면 기동 실패. */
    @Bean(destroyMethod = "close")
    @ConditionalOnProperty(name = "spatialcam.search.interpreter", havingValue = "llm")
    Object llmKeepAlive(QueryInterpreter interpreter,
                        @Value("${spatialcam.search.llm.keep-alive:4m}") String every) {
        Duration d = InterpreterKeepAlive.checked(DurationStyle.detectAndParse(every));
        if (!d.isZero() && interpreter instanceof FallbackQueryInterpreter f
                && f.primary() instanceof ClaudeQueryInterpreter c) {
            log.info("search interpreter keep-alive every {}s", d.toSeconds());
            return new InterpreterKeepAlive(c::keepAlive, d);
        }
        return (AutoCloseable) () -> { };   // 꺼짐·키 없음 — 정리할 것 없음
    }

    static final Duration MAX_TIMEOUT = Duration.ofSeconds(5);
    static final Set<String> EFFORTS = Set.of("low", "medium", "high");

    static QueryInterpreter build(RuleBasedQueryInterpreter rule, String apiKey, String baseUrl, String model,
                                  String effort, Duration timeout) {
        return build(rule, new QueryParser(), apiKey, baseUrl, model, effort, timeout, 4, 20);
    }

    static QueryInterpreter build(RuleBasedQueryInterpreter rule, QueryParser parser, String apiKey, String baseUrl,
                                  String model, String effort, Duration timeout, int maxConcurrent, int perUserPerMinute) {
        if (timeout == null || timeout.isZero() || timeout.isNegative() || timeout.compareTo(MAX_TIMEOUT) > 0) {
            throw new IllegalArgumentException("spatialcam.search.llm.timeout must be > 0 and <= 5s: " + timeout);
        }
        if (effort == null || !EFFORTS.contains(effort)) {
            throw new IllegalArgumentException("spatialcam.search.llm.effort must be one of " + EFFORTS + ": " + effort);
        }
        if (model == null || model.isBlank()) {
            throw new IllegalArgumentException("spatialcam.search.llm.model must not be blank");
        }
        InterpreterLimiter limiter = new InterpreterLimiter(maxConcurrent, perUserPerMinute, Clock.systemUTC());
        apiKey = apiKey == null ? null : apiKey.strip();   // .env 끝 공백·CR(복사 실수)이 헤더를 깨지 않게
        if (apiKey == null || apiKey.isEmpty()) {
            log.warn("search interpreter: llm requested but no API key is configured -> rule-based interpretation");
            return rule;
        }
        // SDK 3.8 은 apiKey 를 정적 자격으로 보고 X-Api-Key 헤더가 없으면 "Authorization: Bearer" 로 싣는다. API 키의 표준
        // 인증 헤더(x-api-key)를 직접 넣는다 — 그러면 SDK 는 Authorization 을 더하지 않는다(시험이 둘 다 단언).
        AnthropicOkHttpClient.Builder client = AnthropicOkHttpClient.builder()
                .apiKey(apiKey)
                .putHeader("x-api-key", apiKey)
                // 구간별(connect/read/write)과 OkHttp callTimeout 을 모두 상한으로 — 전체 상한은 해석기의 get(timeout) 이 지킨다
                .timeout(Timeout.builder().connect(timeout).read(timeout).write(timeout).request(timeout).build())
                .maxRetries(0);
        if (baseUrl != null && !baseUrl.isBlank()) {
            client.baseUrl(baseUrl);   // 시험용 mock 서버
        }
        AnthropicClient built = client.build();
        log.info("search interpreter: llm (model={}, effort={}, thinking={}, timeout={}ms, concurrent={}, perUserPerMinute={})"
                        + " with rule-based fallback", model, effort, ClaudeQueryInterpreter.thinkingMode(model),
                timeout.toMillis(), maxConcurrent, perUserPerMinute);
        return new FallbackQueryInterpreter(new ClaudeQueryInterpreter(built, model, effort, timeout, parser), rule,
                new InterpretationValidator(), limiter);
    }
}
