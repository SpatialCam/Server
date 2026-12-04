package com.spatialcam.server.search;

import java.io.InterruptedIOException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.concurrent.TimeoutException;

import com.anthropic.client.AnthropicClient;
import com.anthropic.core.JsonValue;
import com.anthropic.models.messages.JsonOutputFormat;
import com.anthropic.models.messages.Message;
import com.anthropic.models.messages.MessageCreateParams;
import com.anthropic.models.messages.OutputConfig;
import com.anthropic.models.messages.StopReason;
import com.anthropic.models.messages.TextBlock;
import com.anthropic.models.messages.ThinkingConfigDisabled;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * 검색어 해석을 Claude API 에 맡기는 {@link QueryInterpreter}(사용자 결정 12-04, 계획 4절). 운영에서는 항상
 * {@link FallbackQueryInterpreter}(이것, 규칙, 검증기)로 감싸 쓴다 — 예외·timeout·불변식 위반은 규칙 해석으로 이어진다.
 *
 * <ul>
 *   <li><b>보내는 것</b>: 검색어 원문, 기준 시각(KST), 등록 이름 목록(원문 그대로 — 사용자 결정, 보고서·설정 문구에 명시).
 *       영상·사진·얼굴·임베딩·이벤트 내용·카메라 id 는 보내지 않는다.</li>
 *   <li><b>받는 것</b>: 구조화 출력(output_config.format, JSON schema) — {@link ParsedQuery} 와 같은 모양 + peopleMode.
 *       검증(V1–V6)은 감싸는 Fallback 이 한다.</li>
 *   <li><b>실패</b>: SDK 재시도 0(클라이언트 설정), 요청 timeout 은 클라이언트에 건다. timeout 은 원인 사슬에 {@link TimeoutException}
 *       을 남겨 던진다(Fallback 이 TIMEOUT 으로 분류). 거절(refusal)·잘림(max_tokens)·JSON 아님 → 예외(ERROR).</li>
 *   <li>로그·예외 메시지에 질의·이름·응답 본문을 넣지 않는다(12절).</li>
 * </ul>
 */
public class ClaudeQueryInterpreter implements QueryInterpreter {

    static final ZoneId KST = QueryParser.KST;
    static final long MAX_TOKENS = 2048;

    /** 고정 지침(요청마다 같다 — 바뀌는 값은 사용자 메시지에). */
    static final String SYSTEM = """
            You turn one Korean home-camera search query into search conditions. Reply only with the JSON object the schema
            describes.
            - from/to: the date or time range the query names, as ISO-8601 with offset +09:00 (Korea time). from is inclusive,
              to is exclusive. Relative words ("어제", "지난주", "최근") are relative to the given reference time. "최근" means
              the last 7 days up to the reference time. null for both when the query names no date range.
            - hoursKst: hours of the day (0-23, Korea time) the query names without a date ("밤", "아침", "3시쯤"), or null.
              If both a single day and a single clock time are named, put the window into from/to instead and use null here.
            - people: registered names the query mentions, copied exactly as they appear in the given list, in query order.
              Match spelling variants and particles ("아들이랑" -> the listed name for 아들), but never return a name that is not
              in the list. Empty list when none.
            - peopleMode: "ALL" only when two or more people are named and the query asks for them together (함께, 같이, 둘이),
              otherwise "ANY".
            - text: what remains of the query after removing the time expressions, the names and their particles, and the
              together words - the description of what happened, in Korean, unchanged in wording. Empty string when nothing
              remains.
            """;

    private final AnthropicClient client;
    private final String model;
    private final OutputConfig.Effort effort;
    private final JsonMapper json = JsonMapper.builder().build();

    public ClaudeQueryInterpreter(AnthropicClient client, String model, String effort) {
        this.client = client;
        this.model = model;
        this.effort = OutputConfig.Effort.of(effort);
    }

    @Override
    public Interpretation interpret(QueryContext ctx) {
        Message response;
        try {
            response = client.messages().create(params(ctx));
        } catch (RuntimeException e) {
            if (Thread.currentThread().isInterrupted()) {
                throw e;   // 요청 스레드 종료 신호 — 플래그는 그대로 둔다
            }
            if (timedOut(e)) {
                throw new IllegalStateException("query interpretation timed out", new TimeoutException());
            }
            throw e;
        }
        StopReason stop = response.stopReason().orElse(null);
        if (StopReason.REFUSAL.equals(stop) || StopReason.MAX_TOKENS.equals(stop)) {
            throw new IllegalStateException("query interpretation stopped: " + stop);
        }
        String text = response.content().stream()
                .flatMap(b -> b.text().stream())
                .map(TextBlock::text)
                .reduce("", String::concat);
        return new Interpretation(parse(text), Interpretation.Source.LLM, null);
    }

    MessageCreateParams params(QueryContext ctx) {
        Map<String, Object> input = new LinkedHashMap<>();
        input.put("query", ctx.query());
        input.put("referenceTime", ctx.reference().atZone(KST).toOffsetDateTime().toString());
        input.put("registeredNames", ctx.names());
        return MessageCreateParams.builder()
                .model(model)
                .maxTokens(MAX_TOKENS)
                .system(SYSTEM)
                // Haiku 5.5 는 thinking 을 생략하면 adaptive — 생각 토큰이 1.5 s·max_tokens 를 먹는다. 짧은 추출이라 끈다(검토 S-4,
                // effort ≤ high 에서 허용 — 설정 검증이 막지 않는 xhigh·max 와 함께 쓰면 API 가 400 → 규칙으로)
                .thinking(ThinkingConfigDisabled.builder().build())
                .outputConfig(OutputConfig.builder()
                        .effort(effort)
                        .format(JsonOutputFormat.builder().schema(schema()).build())
                        .build())
                .addUserMessage(json.writeValueAsString(input))
                .build();
    }

    static JsonOutputFormat.Schema schema() {
        Map<String, Object> nullableString = Map.of("anyOf", List.of(Map.of("type", "string"), Map.of("type", "null")));
        Map<String, Object> hours = Map.of("anyOf", List.of(
                Map.of("type", "array", "items", Map.of("type", "integer")), Map.of("type", "null")));
        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("from", nullableString);
        properties.put("to", nullableString);
        properties.put("hoursKst", hours);
        properties.put("people", Map.of("type", "array", "items", Map.of("type", "string")));
        properties.put("peopleMode", Map.of("type", "string", "enum", List.of("ANY", "ALL")));
        properties.put("text", Map.of("type", "string"));
        return JsonOutputFormat.Schema.builder()
                .putAdditionalProperty("type", JsonValue.from("object"))
                .putAdditionalProperty("properties", JsonValue.from(properties))
                .putAdditionalProperty("required", JsonValue.from(List.copyOf(properties.keySet())))
                .putAdditionalProperty("additionalProperties", JsonValue.from(false))
                .build();
    }

    /** 구조화 출력 → ParsedQuery. 모양이 틀리면 예외(내용은 메시지에 넣지 않는다). */
    ParsedQuery parse(String body) {
        JsonNode n;
        try {
            n = json.readTree(body);
        } catch (RuntimeException e) {
            throw new IllegalStateException("query interpretation is not JSON");
        }
        if (n == null || !n.isObject()) {
            throw new IllegalStateException("query interpretation is not a JSON object");
        }
        Instant from = instant(n.get("from"));
        Instant to = instant(n.get("to"));
        TreeSet<Integer> hours = null;
        JsonNode h = n.get("hoursKst");
        if (h != null && h.isArray()) {
            hours = new TreeSet<>();
            for (JsonNode x : h) {
                if (!x.isIntegralNumber()) {
                    throw new IllegalStateException("query interpretation has a non-integer hour");
                }
                hours.add(x.intValue());
            }
        }
        List<String> people = new ArrayList<>();
        JsonNode p = n.get("people");
        if (p != null && p.isArray()) {
            p.forEach(x -> people.add(x.asString()));
        }
        ParsedQuery.PeopleMode mode = "ALL".equals(text(n.get("peopleMode")))
                ? ParsedQuery.PeopleMode.ALL : ParsedQuery.PeopleMode.ANY;
        try {
            return new ParsedQuery(from, to, hours, text(n.get("text")), people, mode);
        } catch (IllegalArgumentException e) {   // from·to 한쪽만 — 모양 위반
            throw new IllegalStateException("query interpretation has an incomplete range");
        }
    }

    private static Instant instant(JsonNode v) {
        String s = text(v);
        if (s == null || s.isBlank()) {
            return null;
        }
        try {
            return OffsetDateTime.parse(s).toInstant();
        } catch (RuntimeException e) {
            throw new IllegalStateException("query interpretation has an unparseable time");
        }
    }

    private static String text(JsonNode v) {
        return v == null || v.isNull() ? null : v.asString();
    }

    /** OkHttp 의 요청 timeout 은 InterruptedIOException("timeout") 이고 SocketTimeoutException 이 아닐 수 있다. */
    static boolean timedOut(Throwable e) {
        Throwable t = e;
        for (int depth = 0; t != null && depth < FallbackQueryInterpreter.MAX_CAUSE_DEPTH; depth++,
                t = t.getCause() == t ? null : t.getCause()) {
            if (t instanceof InterruptedIOException || FallbackQueryInterpreter.isTimeout(t)) {
                return true;
            }
        }
        return false;
    }
}
