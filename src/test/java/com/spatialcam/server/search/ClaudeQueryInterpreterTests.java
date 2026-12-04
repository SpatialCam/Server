package com.spatialcam.server.search;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.sun.net.httpserver.HttpServer;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * LLM 해석기 — 실제 API 를 부르지 않는다. 로컬 HTTP mock(JDK HttpServer)을 base-url 로 두고 SDK 가 보내는 요청과 응답 처리,
 * Fallback 조립(timeout·오류·거절·불변식 위반 → 규칙)을 본다. 운영 조립과 같은 {@link QueryInterpreterConfig#build} 를 쓴다.
 */
class ClaudeQueryInterpreterTests {

    private static final Instant REF = Instant.parse("2026-11-25T12:00:00Z");   // 수요일 21:00 KST
    private static final List<String> NAMES = List.of("엄마", "아빠", "아들");
    private static final String FAKE_KEY = "test-key-not-real";

    private final JsonMapper json = JsonMapper.builder().build();
    private final RuleBasedQueryInterpreter rule = new RuleBasedQueryInterpreter(new QueryParser());
    private final List<String> requests = new CopyOnWriteArrayList<>();
    private final AtomicInteger calls = new AtomicInteger();
    private volatile int status = 200;
    private volatile String reply;
    private volatile long delayMs;
    private HttpServer server;

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", ex -> {
            calls.incrementAndGet();
                        // 키 값은 기록하지 않는다 — 표준 x-api-key 헤더로만 실렸는지(Authorization 없음)
            boolean keySent = FAKE_KEY.equals(ex.getRequestHeaders().getFirst("x-api-key"))
                    && ex.getRequestHeaders().get("x-api-key").size() == 1
                    && !ex.getRequestHeaders().containsKey("authorization");
            requests.add(ex.getRequestURI().getPath() + " " + keySent + " "
                    + new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            try {
                Thread.sleep(delayMs);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            byte[] body = reply.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("content-type", "application/json");
            try {
                ex.sendResponseHeaders(status, body.length);
                try (OutputStream out = ex.getResponseBody()) {
                    out.write(body);
                }
            } catch (IOException ignored) {
                // 클라이언트가 timeout 으로 끊음
            }
        });
        server.start();
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    private QueryInterpreter interpreter(Duration timeout) {
        return QueryInterpreterConfig.build(rule, FAKE_KEY, "http://127.0.0.1:" + server.getAddress().getPort(),
                "claude-haiku-5-5", "low", timeout);
    }

    private QueryInterpreter interpreter() {
        return interpreter(Duration.ofSeconds(5));
    }

    private static QueryContext ctx(String query) {
        return new QueryContext(query, REF, NAMES);
    }

    /** 모델이 구조화 출력으로 돌려준 JSON(문자열)을 Messages API 응답으로 감싼다. */
    private String message(String structured, String stopReason) {
        return json.writeValueAsString(java.util.Map.of(
                "id", "msg_test", "type", "message", "role", "assistant", "model", "claude-haiku-5-5",
                "content", List.of(java.util.Map.of("type", "text", "text", structured)),
                "stop_reason", stopReason,
                "usage", java.util.Map.of("input_tokens", 10, "output_tokens", 10)));
    }

    private void answer(String structured) {
        reply = message(structured, "end_turn");
    }

    @Test
    void aStructuredAnswerBecomesTheInterpretationAndTheRequestCarriesOnlyQueryTimeAndNames() {
        answer("""
                {"from":"2026-11-24T00:00:00+09:00","to":"2026-11-25T00:00:00+09:00","hoursKst":null,
                 "people":["아빠","아들"],"peopleMode":"ALL","text":"거실에 있는 장면"}""");

        Interpretation result = interpreter().interpret(ctx("어제 아빠랑 아들이 같이 거실에 있는 장면"));

        assertThat(result.source()).isEqualTo(Interpretation.Source.LLM);
        ParsedQuery p = result.parsed();
        assertThat(p.from()).isEqualTo(Instant.parse("2026-11-23T15:00:00Z"));
        assertThat(p.to()).isEqualTo(Instant.parse("2026-11-24T15:00:00Z"));
        assertThat(p.hoursKst()).isNull();
        assertThat(p.people()).containsExactly("아빠", "아들");
        assertThat(p.peopleMode()).isEqualTo(ParsedQuery.PeopleMode.ALL);
        assertThat(p.text()).isEqualTo("거실에 있는 장면");

        assertThat(requests).hasSize(1);
        String[] parts = requests.get(0).split(" ", 3);
        assertThat(parts[0]).isEqualTo("/v1/messages");
        assertThat(parts[1]).isEqualTo("true");
        JsonNode body = json.readTree(parts[2]);
        assertThat(body.get("model").asString()).isEqualTo("claude-haiku-5-5");
        assertThat(body.get("output_config").get("effort").asString()).isEqualTo("low");
        assertThat(body.get("thinking").get("type").asString()).isEqualTo("disabled");   // 검토 S-4
        JsonNode schema = body.get("output_config").get("format").get("schema");
        assertThat(body.get("output_config").get("format").get("type").asString()).isEqualTo("json_schema");
        assertThat(schema.get("additionalProperties").asBoolean()).isFalse();
        assertThat(schema.get("required")).hasSize(6);
        JsonNode user = json.readTree(body.get("messages").get(0).get("content").asString());
        assertThat(user.get("query").asString()).isEqualTo("어제 아빠랑 아들이 같이 거실에 있는 장면");
        assertThat(user.get("referenceTime").asString()).isEqualTo("2026-11-25T21:00+09:00");
        assertThat(user.get("registeredNames")).hasSize(3);
        assertThat(user.properties()).extracting(java.util.Map.Entry::getKey)
                .containsExactly("query", "referenceTime", "registeredNames");
    }

    @Test
    void hoursAndEmptyFieldsAreRead() {
        answer("""
                {"from":null,"to":null,"hoursKst":[22,23,0],"people":[],"peopleMode":"ANY","text":"넘어진 영상"}""");

        Interpretation result = interpreter().interpret(ctx("밤에 넘어진 영상"));

        assertThat(result.source()).isEqualTo(Interpretation.Source.LLM);
        assertThat(result.parsed().from()).isNull();
        assertThat(result.parsed().hoursKst()).containsExactly(0, 22, 23);
        assertThat(result.parsed().people()).isEmpty();
    }

    @Test
    void aSlowAnswerTimesOutWithoutRetryAndFallsBackToRules() {
        answer("{\"from\":null,\"to\":null,\"hoursKst\":null,\"people\":[],\"peopleMode\":\"ANY\",\"text\":\"x\"}");
        delayMs = 1500;

        Interpretation result = interpreter(Duration.ofMillis(300)).interpret(ctx("어제 엄마가 넘어진 영상"));

        assertThat(result.label()).isEqualTo("fallback(timeout)");
        assertThat(result.parsed()).isEqualTo(rule.interpret(ctx("어제 엄마가 넘어진 영상")).parsed());
        assertThat(calls.get()).isEqualTo(1);   // 재시도 0
    }

    @Test
    void anApiErrorFallsBackWithoutRetry() {
        status = 529;
        reply = "{\"type\":\"error\",\"error\":{\"type\":\"overloaded_error\",\"message\":\"Overloaded\"}}";

        Interpretation result = interpreter().interpret(ctx("엄마"));

        assertThat(result.label()).isEqualTo("fallback(error)");
        assertThat(calls.get()).isEqualTo(1);
    }

    @Test
    void aRefusalTruncationOrNonJsonAnswerFallsBack() {
        reply = message("{}", "refusal");
        assertThat(interpreter().interpret(ctx("엄마")).label()).isEqualTo("fallback(error)");

        reply = message("{\"from\":null,\"to\":", "max_tokens");
        assertThat(interpreter().interpret(ctx("엄마")).label()).isEqualTo("fallback(error)");

        answer("not json");
        assertThat(interpreter().interpret(ctx("엄마")).label()).isEqualTo("fallback(error)");

        answer("{\"from\":\"2026-11-24T00:00:00+09:00\",\"to\":null,\"hoursKst\":null,\"people\":[],"
                + "\"peopleMode\":\"ANY\",\"text\":\"\"}");   // 범위 한쪽만
        assertThat(interpreter().interpret(ctx("엄마")).label()).isEqualTo("fallback(error)");
    }

    @Test
    void aNameOutsideTheRegisteredListIsInvalidAndFallsBack() {
        answer("{\"from\":null,\"to\":null,\"hoursKst\":null,\"people\":[\"할머니\"],\"peopleMode\":\"ANY\","
                + "\"text\":\"넘어진 영상\"}");

        Interpretation result = interpreter().interpret(ctx("할머니가 넘어진 영상"));

        assertThat(result.label()).isEqualTo("fallback(invalid)");
    }

    @Test
    void withoutAnApiKeyTheRuleInterpreterIsUsedAndNothingIsSent() {
        QueryInterpreter built = QueryInterpreterConfig.build(rule, " ", "http://127.0.0.1:"
                + server.getAddress().getPort(), "claude-haiku-5-5", "low", Duration.ofSeconds(1));

        assertThat(built).isSameAs(rule);
        assertThat(built.interpret(ctx("엄마")).source()).isEqualTo(Interpretation.Source.RULE);
        assertThat(calls.get()).isZero();
    }
}
