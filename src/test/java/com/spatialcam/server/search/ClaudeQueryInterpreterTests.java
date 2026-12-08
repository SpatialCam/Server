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
    /** > 0 이면 헤더를 바로 보내고 본문을 이 간격(ms)으로 한 바이트씩 — 구간별 read timeout 은 안 걸리고 전체 상한만 걸린다. */
    private volatile long trickleMs;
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
            byte[] body = (ex.getRequestURI().getPath().startsWith("/v1/models")
                    ? "{\"data\":[],\"has_more\":false,\"first_id\":null,\"last_id\":null}" : reply)
                    .getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("content-type", "application/json");
            try {
                ex.sendResponseHeaders(status, body.length);
                try (OutputStream out = ex.getResponseBody()) {
                    if (trickleMs > 0) {
                        for (byte x : body) {
                            out.write(x);
                            out.flush();
                            Thread.sleep(trickleMs);
                        }
                    } else {
                        out.write(body);
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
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
        assertThat(schema.get("required")).hasSize(9);
        JsonNode props = schema.get("properties");
        assertThat(props.get("types").get("items").get("enum")).extracting(JsonNode::asString)
                .containsExactly("LOITERING", "FALL", "TRANSIT", "UNKNOWN_DETECTED");
        assertThat(props.get("subjects").get("items").get("enum")).extracting(JsonNode::asString)
                .containsExactly("person", "cat", "dog");
        JsonNode place = props.get("places").get("items");
        assertThat(place.get("additionalProperties").asBoolean()).isFalse();
        assertThat(place.get("required")).extracting(JsonNode::asString).containsExactly("furniture", "relation");
        assertThat(place.get("properties").get("furniture").get("enum")).hasSize(11);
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

    /**
     * 전체 상한(실측 b: 첫 요청 2.5 s 가 1.5 s 에서 안 잘림): 헤더는 바로 오고 본문이 조금씩 오면 구간별 read timeout 은 걸리지 않는다
     * — 해석기의 전체 상한이 자른다.
     */
    @Test
    void theOverallDeadlineHoldsEvenWhenBytesKeepArriving() {
        answer("{\"from\":null,\"to\":null,\"hoursKst\":null,\"people\":[],\"peopleMode\":\"ANY\",\"text\":\"x\"}");
        trickleMs = 20;   // 본문 수백 바이트 → 수 초

        long started = System.nanoTime();
        Interpretation result = interpreter(Duration.ofMillis(400)).interpret(ctx("엄마"));
        long tookMs = (System.nanoTime() - started) / 1_000_000;

        assertThat(result.label()).isEqualTo("fallback(timeout)");
        assertThat(tookMs).isLessThan(1500);
    }

    /** 지침의 시간대 정의·예시는 규칙 파서에서 온다 — 두 경로가 같은 "저녁"·"밤"·"N시쯤" 을 쓴다. */
    @Test
    void theInstructionsCarryTheRuleParsersDayPartsAndExamples() {
        answer("{\"from\":null,\"to\":null,\"hoursKst\":null,\"people\":[],\"peopleMode\":\"ANY\",\"text\":\"x\"}");
        interpreter().interpret(ctx("엄마"));
        String system = json.readTree(requests.get(0).split(" ", 3)[2]).get("system").asString();

        for (QueryParser.Period p : QueryParser.PERIODS) {
            assertThat(system).contains(p.word() + " = hours " + p.startHour() + "-" + (p.endHour() - 1));
        }
        QueryParser parser = new QueryParser();
        for (String q : ClaudeQueryInterpreter.RULE_EXAMPLES) {
            ParsedQuery expected = ClaudeQueryInterpreter.ruleAnswer(parser, q);   // 시간·이름 + 종류·주체·위치(규칙)
            assertThat(system).contains("query: " + q + "\nanswer: "
                    + json.writeValueAsString(ClaudeQueryInterpreter.answer(expected)));
        }
        assertThat(system).contains("\"hoursKst\":[18,19,20,21]");                  // 오늘 저녁 = 저녁 시간대 유지
        assertThat(system).contains("query: 오후 5시 아들\nanswer: {\"from\":null,\"to\":null,\"hoursKst\":[16,17]");
        assertThat(system).contains("query: 어제 오후 5시쯤 아빠\nanswer: {\"from\":\"2026-11-24T16:00+09:00\",\"to\":\"2026-11-24T18:00+09:00\"");
        // 닫힌 어휘(검색 조건 필터 12-08): 종류·주체·가구가 뜻과 함께, 예시는 종류·주체·위치와 그 결합을 덮는다
        for (SearchVocabulary.EventKind k : SearchVocabulary.EventKind.values()) {
            assertThat(system).contains(k.name() + " = " + k.meaning());
        }
        for (SearchVocabulary.Subject x : SearchVocabulary.Subject.values()) {
            assertThat(system).contains(x.wire() + " = " + x.meaning());
        }
        assertThat(system).contains("couch = 소파/쇼파/카우치", "tv = TV/tv/티비");
        assertThat(system).contains("query: 머무는 영상\nanswer: {\"from\":null,\"to\":null,\"hoursKst\":null,\"people\":[],"
                + "\"peopleMode\":\"ANY\",\"types\":[\"LOITERING\"],\"subjects\":[],\"places\":[],\"text\":\"\"}");
        assertThat(system).contains("query: 소파 위에 있는 고양이\nanswer: {\"from\":null,\"to\":null,\"hoursKst\":null,"
                + "\"people\":[],\"peopleMode\":\"ANY\",\"types\":[],\"subjects\":[\"cat\"],"
                + "\"places\":[{\"furniture\":\"couch\",\"relation\":\"ON\"}],\"text\":\"\"}");
        assertThat(system).contains("query: 모르는 사람이 넘어진\nanswer: {\"from\":null,\"to\":null,\"hoursKst\":null,"
                + "\"people\":[],\"peopleMode\":\"ANY\",\"types\":[\"FALL\"],\"subjects\":[],\"places\":[],"
                + "\"text\":\"모르는 사람이\"}");
        assertThat(system).contains("\"types\":[\"UNKNOWN_DETECTED\"]");               // 낯선 사람 단독
        // 지침 크기 상한 — 지연 예산(2 s timeout) 안에서 입력 토큰이 늘어나지 않게 지켜보는 값(12-08 실측: 6,775자 — 이전 3,317자)
        assertThat(system.length()).isLessThan(9_000);
    }

    /** 종류·주체·위치는 enum 만 고르게 하지만, 목록 밖 값이 와도 검증기가 그 값만 버리고 나머지 해석은 쓴다(V7 — 거부가 아니다). */
    @Test
    void conditionValuesOutsideTheVocabularyAreDroppedAndTheRestIsKept() {
        answer("""
                {"from":null,"to":null,"hoursKst":null,"people":["엄마"],"peopleMode":"ANY",
                 "types":["LOITERING","SLEEPING"],"subjects":["cat","horse"],
                 "places":[{"furniture":"couch","relation":"ON"},{"furniture":"spaceship","relation":null},
                           {"furniture":"bed","relation":"BESIDE"},{"furniture":"tv","relation":null}],
                 "text":""}""");

        Interpretation result = interpreter().interpret(ctx("엄마 고양이랑 소파 위에서 머무는 영상"));

        assertThat(result.source()).isEqualTo(Interpretation.Source.LLM);
        ParsedQuery p = result.parsed();
        assertThat(p.types()).containsExactly("LOITERING");
        assertThat(p.subjects()).containsExactly("cat");
        assertThat(p.places()).containsExactly(new ParsedQuery.Place(57, "ON"), new ParsedQuery.Place(62, null));
        assertThat(p.people()).containsExactly("엄마");
        assertThat(p.text()).isEmpty();   // 조건만 남은 해석은 V6(빈 해석) 위반이 아니다
    }

    /**
     * 스키마를 어긴 모양(구조화 출력이 보장하지만 방어): types·subjects 가 배열이 아닌 문자열, relation 이 숫자·객체, furniture 가 배열,
     * places 원소가 객체가 아님 → 그 값만 버려지고 예외 없이 나머지 해석을 쓴다(리뷰 테스트 공백).
     */
    @Test
    void malformedConditionShapesAreDroppedWithoutFailingTheInterpretation() {
        answer("""
                {"from":null,"to":null,"hoursKst":null,"people":["엄마"],"peopleMode":"ANY",
                 "types":"FALL","subjects":"cat",
                 "places":[{"furniture":"couch","relation":1},{"furniture":"bed","relation":{"is":"ON"}},
                           "tv",3,null,["sink"],{"furniture":["tv"],"relation":null},
                           {"furniture":"chair","relation":"IN_FRONT"}],
                 "text":"거실"}""");

        Interpretation result = interpreter().interpret(ctx("엄마 거실 의자 앞"));

        assertThat(result.source()).isEqualTo(Interpretation.Source.LLM);
        ParsedQuery p = result.parsed();
        assertThat(p.types()).isEmpty();
        assertThat(p.subjects()).isEmpty();
        assertThat(p.places()).containsExactly(new ParsedQuery.Place(56, "IN_FRONT"));
        assertThat(p.people()).containsExactly("엄마");
        assertThat(p.text()).isEqualTo("거실");
    }

    /**
     * 검증기 V8(검토 S2·S3, 재검토 S1): LLM 이 선택 표현 없이 종류를 여럿 내고 버린 종류의 낱말을 지우거나 기능어("누가")를 남겨도 규칙
     * 해석과 같은 결과 — FALL + "들어와서"(버린 TRANSIT 의 낱말은 의미 문장에).
     */
    @Test
    void theModelsKindsAndLeftoversFollowTheRuleInterpretersRules() {
        String query = "누가 들어와서 넘어진 영상";
        ParsedQuery byRule = rule.interpret(ctx(query)).parsed();
        assertThat(byRule.types()).containsExactly("FALL");
        assertThat(byRule.text()).isEqualTo("들어와서");
        for (String left : List.of("누가", "")) {
            answer("""
                    {"from":null,"to":null,"hoursKst":null,"people":[],"peopleMode":"ANY",
                     "types":["TRANSIT","FALL"],"subjects":[],"places":[],"text":"%s"}""".formatted(left));

            Interpretation result = interpreter().interpret(ctx(query));

            assertThat(result.label()).as(left).isEqualTo("llm");
            assertThat(result.parsed()).as(left).isEqualTo(byRule);
        }

        answer("""
                {"from":null,"to":null,"hoursKst":null,"people":[],"peopleMode":"ANY",
                 "types":["TRANSIT","FALL"],"subjects":[],"places":[],"text":""}""");
        assertThat(interpreter().interpret(ctx("넘어지거나 나간 사람")).parsed().types()).containsExactly("FALL", "TRANSIT");
    }

    @Test
    void aConditionOnlyAnswerIsAValidFilterOnlyQuery() {
        answer("""
                {"from":null,"to":null,"hoursKst":null,"people":[],"peopleMode":"ANY",
                 "types":["LOITERING"],"subjects":[],"places":[],"text":""}""");

        Interpretation result = interpreter().interpret(ctx("머무는 영상"));

        assertThat(result.label()).isEqualTo("llm");
        assertThat(result.parsed().filterOnly()).isTrue();
        assertThat(result.parsed().types()).containsExactly("LOITERING");
    }

    /** 모델별 thinking 끄기: Haiku disabled, Sonnet 5.5 between_tools(disabled 는 400), Opus 는 보내지 않음. */
    @Test
    void thinkingIsTurnedOffTheWayEachModelAccepts() {
        answer("{\"from\":null,\"to\":null,\"hoursKst\":null,\"people\":[],\"peopleMode\":\"ANY\",\"text\":\"x\"}");
        for (String model : List.of("claude-haiku-5-5", "claude-sonnet-5-5", "claude-opus-5-5", "claude-haiku-9-9")) {
            QueryInterpreterConfig.build(rule, FAKE_KEY, "http://127.0.0.1:" + server.getAddress().getPort(), model, "low",
                    Duration.ofSeconds(5)).interpret(ctx("엄마"));
        }
        List<JsonNode> bodies = requests.stream().map(r -> json.readTree(r.split(" ", 3)[2])).toList();
        assertThat(bodies.get(0).get("thinking").get("type").asString()).isEqualTo("disabled");
        assertThat(bodies.get(1).get("thinking").get("type").asString()).isEqualTo("between_tools");
        assertThat(bodies.get(2).has("thinking")).isFalse();
        assertThat(bodies.get(3).has("thinking")).as("확인하지 않은 모델은 보내지 않는다(검토 S-5)").isFalse();
        assertThat(ClaudeQueryInterpreter.thinkingMode("claude-haiku-9-9")).isEqualTo("model default");
        assertThat(ClaudeQueryInterpreter.thinkingMode(" claude-haiku-5-5-20261015 ")).isEqualTo("disabled");   // 스냅샷·공백
        assertThat(ClaudeQueryInterpreter.thinkingMode("claude-sonnet-5-5-20261101")).isEqualTo("between_tools");
        assertThat(bodies).allSatisfy(b -> assertThat(b.get("output_config").get("effort").asString()).isEqualTo("low"));
    }

    /** warm-up: 모델 목록 GET 1회(토큰 비용 없음), 실패해도 예외 없음. */
    @Test
    void warmUpOpensTheConnectionWithAModelListAndIgnoresFailure() throws Exception {
        FallbackQueryInterpreter f = (FallbackQueryInterpreter) interpreter();
        ((ClaudeQueryInterpreter) f.primary()).warmUp();
        for (int i = 0; i < 50 && requests.isEmpty(); i++) {
            Thread.sleep(20);
        }
        assertThat(requests).anySatisfy(r -> assertThat(r).startsWith("/v1/models "));

        server.stop(0);
        ((ClaudeQueryInterpreter) f.primary()).warmUp();   // 서버 없음 — 던지지 않는다
    }

    /** keep-alive: 주기마다 모델 목록 GET, 닫으면 멈춘다(주기는 시험용으로 짧게 — 운영 범위 검사는 설정 시험). */
    @Test
    void keepAlivePingsTheModelListUntilClosed() throws Exception {
        FallbackQueryInterpreter f = (FallbackQueryInterpreter) interpreter();
        InterpreterKeepAlive keepAlive = new InterpreterKeepAlive(((ClaudeQueryInterpreter) f.primary())::keepAlive,
                Duration.ofMillis(50));
        for (int i = 0; i < 100 && models() < 3; i++) {
            Thread.sleep(20);
        }
        keepAlive.close();
        Thread.sleep(150);
        long after = models();
        Thread.sleep(300);

        assertThat(after).isGreaterThanOrEqualTo(3);
        assertThat(models()).isEqualTo(after);   // 닫은 뒤 더 없음
        assertThat(requests).noneMatch(r -> r.startsWith("/v1/messages"));   // 토큰 드는 호출 없음
    }

    /** 한 번이 Error 를 던져도 다음 주기는 돈다(ScheduledExecutor 는 던진 작업의 이후 실행을 멈춘다 — 검토 nit). */
    @Test
    void keepAliveSurvivesAnErrorInOnePing() throws Exception {
        java.util.concurrent.atomic.AtomicInteger runs = new java.util.concurrent.atomic.AtomicInteger();
        try (InterpreterKeepAlive keepAlive = new InterpreterKeepAlive(() -> {
            if (runs.incrementAndGet() == 1) {
                throw new AssertionError("first ping fails");
            }
        }, Duration.ofMillis(30))) {
            for (int i = 0; i < 100 && runs.get() < 3; i++) {
                Thread.sleep(20);
            }
        }
        assertThat(runs.get()).isGreaterThanOrEqualTo(3);
    }

    private long models() {
        return requests.stream().filter(r -> r.startsWith("/v1/models")).count();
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
