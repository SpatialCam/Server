package com.spatialcam.server.search;

import java.io.InterruptedIOException;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.anthropic.client.AnthropicClient;
import com.anthropic.core.JsonValue;
import com.anthropic.models.messages.JsonOutputFormat;
import com.anthropic.models.messages.Message;
import com.anthropic.models.messages.MessageCreateParams;
import com.anthropic.models.messages.OutputConfig;
import com.anthropic.models.messages.StopReason;
import com.anthropic.models.messages.TextBlock;
import com.anthropic.models.messages.ThinkingConfigBetweenTools;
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
 *   <li><b>받는 것</b>: 구조화 출력(output_config.format, JSON schema) — {@link ParsedQuery} 와 같은 모양 + peopleMode
 *       + 종류·주체·위치 조건(검색 조건 필터 12-08 — 닫힌 어휘 {@link SearchVocabulary} 의 enum 만 고른다. SQL·필터는 서버가 만든다).
 *       검증(V1–V7)은 감싸는 Fallback 이 한다.</li>
 *   <li><b>실패</b>: SDK 재시도 0(클라이언트 설정). 전체 상한은 비동기 호출의 get(timeout) — 구간별 OkHttp timeout 만으로는 첫 연결
 *       + 응답이 상한을 넘었다(실측 2.5 s / 1.5 s). timeout 은 원인 사슬에 {@link TimeoutException} 을 남겨 던진다(Fallback 이 TIMEOUT). 거절(refusal)·잘림(max_tokens)·JSON 아님 → 예외(ERROR).</li>
 *   <li>로그·예외 메시지에 질의·이름·응답 본문을 넣지 않는다(12절).</li>
 * </ul>
 */
public class ClaudeQueryInterpreter implements QueryInterpreter {

    private static final Logger log = LoggerFactory.getLogger(ClaudeQueryInterpreter.class);

    static final ZoneId KST = QueryParser.KST;
    static final long MAX_TOKENS = 2048;

    /** few-shot 기준 시각·이름(예시 전용 — 실제 요청은 사용자 메시지의 값을 쓴다). */
    static final Instant EXAMPLE_REFERENCE = Instant.parse("2026-11-25T12:00:00Z");   // 수 21:00 KST
    static final List<String> EXAMPLE_NAMES = List.of("아빠", "아들");
    /** 규칙 파서로 정답을 만드는 예시 — 시간대·시각 해석이 규칙과 같아지게(사용자 결정 12-04, 실측 b). */
    static final List<String> RULE_EXAMPLES = List.of("오늘 저녁 넘어진 영상", "어제 오후 5시쯤 아빠", "오후 3시쯤 넘어진 사람",
            "오후 5시 아들",   // 날짜 없는 시각 = 시 목록(Haiku 가 오늘을 지어내던 것 — 실측 b)
            "밤에 침대 근처에 있던 사람", "어제 밤 1시 아들", "아빠랑 아들 함께 있는 장면", "최근 아들이 머문 장면",
            // 종류·주체·위치(검색 조건 필터 12-08) — 정답은 규칙 해석(QueryParser + ConditionWords)의 실제 출력
            "머무는 영상", "소파 위에 있는 고양이", "TV 앞에서 넘어진 사람", "낯선 사람", "모르는 사람이 넘어진",
            "어제 강아지가 침대 위에서 오래 머문 장면",
            "현관으로 들어와서 넘어진 사람",   // 종류 하나(FALL 우선), 버린 종류의 낱말은 text 에(검토 S2)
            "빨간 옷 입은 사람");

    private final AnthropicClient client;
    private final String model;
    private final OutputConfig.Effort effort;
    private final Duration timeout;
    private final String system;
    private final JsonMapper json = JsonMapper.builder().build();

    public ClaudeQueryInterpreter(AnthropicClient client, String model, String effort, Duration timeout,
                                  QueryParser parser) {
        this.client = client;
        this.model = model;
        this.effort = OutputConfig.Effort.of(effort);
        this.timeout = timeout;
        this.system = system(parser);
    }

    /**
     * 고정 지침(프로세스 동안 같다 — 바뀌는 값은 사용자 메시지에). 시간대 정의는 {@link QueryParser#PERIODS}, 예시의 정답은 규칙 파서의
     * 실제 출력이라 규칙이 바뀌면 지침도 같이 바뀐다. 규칙이 못 읽는 표현(호칭 변형·"N분 전")만 손으로 쓴 예시.
     */
    String system(QueryParser parser) {
        StringBuilder periods = new StringBuilder();
        for (QueryParser.Period p : QueryParser.PERIODS) {
            periods.append(periods.isEmpty() ? "" : ", ").append(p.word()).append(" = hours ").append(p.startHour())
                    .append("-").append(p.endHour() - 1);
        }
        StringBuilder examples = new StringBuilder();
        for (String q : RULE_EXAMPLES) {
            example(examples, q, ruleAnswer(parser, q));
        }
        example(examples, "아들내미 이동", new ParsedQuery(null, null, null, "", List.of("아들"))
                .withConditions(List.of("TRANSIT"), List.of(), List.of()));
        example(examples, "10분 전 넘어진 사람", new ParsedQuery(EXAMPLE_REFERENCE.minusSeconds(600), EXAMPLE_REFERENCE,
                null, "", List.of()).withConditions(List.of("FALL"), List.of(), List.of()));
        example(examples, "냥이가 식탁에 올라간 장면", new ParsedQuery(null, null, null, "올라간", List.of())
                .withConditions(List.of(), List.of("cat"), List.of(new ParsedQuery.Place(60, null))));
        example(examples, "쓰러지거나 밖으로 나간 사람", new ParsedQuery(null, null, null, "밖으로", List.of())
                .withConditions(List.of("FALL", "TRANSIT"), List.of(), List.of()));
        StringBuilder kinds = new StringBuilder();
        for (SearchVocabulary.EventKind k : SearchVocabulary.EventKind.values()) {
            kinds.append("\n    ").append(k.name()).append(" = ").append(k.meaning());
        }
        StringBuilder subjects = new StringBuilder();
        for (SearchVocabulary.Subject x : SearchVocabulary.Subject.values()) {
            subjects.append("\n    ").append(x.wire()).append(" = ").append(x.meaning());
        }
        StringBuilder furniture = new StringBuilder();
        for (SearchVocabulary.Furniture f : SearchVocabulary.FURNITURE) {
            furniture.append(furniture.isEmpty() ? "" : ", ").append(f.key()).append(" = ")
                    .append(String.join("/", f.words().stream().distinct().toList()));
        }
        return """
                You turn one Korean home-camera search query into search conditions. Reply only with the JSON object the schema
                describes. Follow the examples exactly; they show the house rules.
                - from/to: the date or time range the query names, as ISO-8601 with offset +09:00 (Korea time). from is inclusive,
                  to is exclusive. Relative words ("어제", "지난주", "최근", "N분 전") are relative to the given reference time.
                  "최근" means the last 7 days up to the reference time. null for both when the query names no date range.
                - hoursKst: hours of the day (0-23, Korea time). Day-part words mean exactly: %s.
                  A clock time "N시" or "N시쯤" means a two-hour window from N-1:00 to N+1:00; 오후/저녁/밤 before it mean PM
                  ("밤 1시" is 1 AM of the next day). If the query names a single day and a single clock time, put that window into
                  from/to and use null here; otherwise list the hours. Keep a day-part word as hoursKst even when a day is named
                  ("오늘 저녁" = today's date range plus the 저녁 hours). null when the query names no hours.
                - people: registered names the query mentions, copied exactly as they appear in the given list, in query order.
                  Match spelling variants, nicknames and particles of a listed name ("아들내미", "아들이랑" -> 아들), but never return a
                  name that is not in the list (a different word such as "아버지" for a listed "아빠" is not a match). Empty list
                  when none.
                - peopleMode: "ALL" only when two or more people are named and the query asks for them together (함께, 같이, 둘이),
                  otherwise "ANY".
                - types: the event kinds the query asks for, only from this list (empty list when the query names no kind):%s
                  Several kinds only as alternatives (거나, 또는, 아니면); otherwise only the first of FALL, LOITERING, TRANSIT.
                - subjects: who or what the event is about, only from this list (empty list when not stated):%s
                  A plain 사람 inside a description ("넘어진 사람", "모르는 사람이") is not a subject condition.
                - places: furniture the subject was at, only from: %s. relation is "ON" for 위, "IN_FRONT" for
                  앞, and null for any other wording (근처, 옆, 에서, 에). Several places mean any of them. Empty list when none.
                - text: what remains after removing the time expressions (including 쯤, 경, 반 and particles attached to them), the
                  names with their particles, the together words, the words whose meaning is fully carried by types, subjects or
                  places (with their particles and a following 있는/있던), and - only when one of those conditions is set - filler
                  such as 영상, 장면, 찾아줘, a plain 사람, and question or count words (누가, 어떤, 혹시, 모두, 두). Keep every other
                  word in Korean, wording unchanged. Empty string when nothing remains.

                Examples (reference time %s, registered names %s):
                %s""".formatted(periods, kinds, subjects, furniture, EXAMPLE_REFERENCE.atZone(KST).toOffsetDateTime(),
                EXAMPLE_NAMES, examples);
    }

    /** 규칙 해석(시간·이름 + 종류·주체·위치)의 예시 기준 결과 — 지침의 예시와 시험이 같은 값을 쓴다. */
    static ParsedQuery ruleAnswer(QueryParser parser, String query) {
        return ConditionWords.apply(parser.parse(query, EXAMPLE_REFERENCE, EXAMPLE_NAMES), query);
    }

    private void example(StringBuilder out, String query, ParsedQuery p) {
        out.append("query: ").append(query).append("\nanswer: ").append(json.writeValueAsString(answer(p))).append("\n");
    }

    /** ParsedQuery → 스키마 모양(예시·시험용). */
    static Map<String, Object> answer(ParsedQuery p) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("from", p.from() == null ? null : p.from().atZone(KST).toOffsetDateTime().toString());
        m.put("to", p.to() == null ? null : p.to().atZone(KST).toOffsetDateTime().toString());
        m.put("hoursKst", p.hoursKst() == null ? null : List.copyOf(p.hoursKst()));
        m.put("people", p.people());
        m.put("peopleMode", p.peopleMode().name());
        m.put("types", p.types());
        m.put("subjects", p.subjects());
        List<Map<String, Object>> places = new ArrayList<>();
        for (ParsedQuery.Place pl : p.places()) {
            Map<String, Object> place = new LinkedHashMap<>();
            place.put("furniture", SearchVocabulary.furniture(pl.classId()).map(SearchVocabulary.Furniture::key)
                    .orElse(String.valueOf(pl.classId())));
            place.put("relation", pl.relation());
            places.add(place);
        }
        m.put("places", places);
        m.put("text", p.text());
        return m;
    }

    @Override
    public Interpretation interpret(QueryContext ctx) {
        // 전체 상한은 여기서 건다: OkHttp 의 connect/read/write 는 구간마다라 첫 연결(TLS)+응답이 합쳐 timeout 을 넘을 수 있다(실측 2.5 s).
        CompletableFuture<Message> call = client.async().messages().create(params(ctx));
        Message response;
        try {
            response = call.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            call.cancel(true);
            throw new IllegalStateException("query interpretation timed out", e);
        } catch (InterruptedException e) {
            call.cancel(true);
            Thread.currentThread().interrupt();
            throw new IllegalStateException("query interpretation interrupted", e);
        } catch (ExecutionException e) {
            Throwable cause = e.getCause() == null ? e : e.getCause();
            if (timedOut(cause)) {
                throw new IllegalStateException("query interpretation timed out", new TimeoutException());
            }
            throw cause instanceof RuntimeException r ? r : new IllegalStateException(cause.getClass().getSimpleName());
        }
        if (log.isDebugEnabled()) {   // 비용·지연 실측용 — 숫자만(질의·응답 본문 없음)
            log.debug("search interpreter usage: model={} input={} output={} stop={}", model,
                    response.usage().inputTokens(), response.usage().outputTokens(), response.stopReason().orElse(null));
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

    /** 기동 직후 연결을 미리 연다(모델 목록 — 토큰 비용 없음). 실패는 무시한다(검색 경로와 무관). */
    void warmUp() {
        ping(false);
    }

    /** keep-alive(사용자 결정 12-04): 같은 호출을 주기적으로 — 연결이 쉬어 닫히지 않게. 결과는 DEBUG 로만. */
    void keepAlive() {
        ping(true);
    }

    private void ping(boolean quiet) {
        try {
            client.async().models().list().whenComplete((page, error) -> {
                String outcome = error == null ? "ok" : error.getClass().getSimpleName();
                if (quiet) {
                    log.debug("search interpreter keep-alive: {}", outcome);
                } else {
                    log.info("search interpreter warm-up: {}", outcome);
                }
            });
        } catch (RuntimeException e) {
            if (quiet) {
                log.debug("search interpreter keep-alive: {}", e.getClass().getSimpleName());
            } else {
                log.info("search interpreter warm-up: {}", e.getClass().getSimpleName());
            }
        }
    }

    /**
     * 모델별 thinking(검토 S-4·S-5, 실측 b): <b>확인한 모델만</b> 끈다 — Haiku 5.5 는 disabled, Sonnet 5.5 는 disabled 가 400 이라
     * between_tools(effort ≤ high). 그 밖의 모델(Opus·Fable·Mythos 처럼 끌 수 없는 것, 아직 확인하지 않은 새 모델)은 thinking 필드를
     * 보내지 않는다 — 모르는 모델에 disabled 를 보내 400 이 나면 모든 검색이 조용히 규칙으로 떨어지기 때문. 기동 로그에 모드를 낸다.
     *
     * @return "disabled" | "between_tools" | "model default"
     */
    static String thinkingMode(String model) {
        // 끝 공백, 날짜 스냅샷 id(claude-haiku-5-5-20261015 등)도 같은 모델로 본다(검토 후속 2)
        String base = model == null ? "" : model.strip().replaceFirst("-\\d{8}$", "");
        return switch (base) {
            case "claude-haiku-5-5" -> "disabled";
            case "claude-sonnet-5-5" -> "between_tools";
            default -> "model default";
        };
    }

    static void thinking(MessageCreateParams.Builder b, String model) {
        switch (thinkingMode(model)) {
            case "disabled" -> b.thinking(ThinkingConfigDisabled.builder().build());
            case "between_tools" -> b.thinking(ThinkingConfigBetweenTools.builder().build());
            default -> { }
        }
    }

    MessageCreateParams params(QueryContext ctx) {
        Map<String, Object> input = new LinkedHashMap<>();
        input.put("query", ctx.query());
        input.put("referenceTime", ctx.reference().atZone(KST).toOffsetDateTime().toString());
        input.put("registeredNames", ctx.names());
        MessageCreateParams.Builder b = MessageCreateParams.builder()
                .model(model)
                .maxTokens(MAX_TOKENS)
                .system(system)
                .outputConfig(OutputConfig.builder()
                        .effort(effort)
                        .format(JsonOutputFormat.builder().schema(schema()).build())
                        .build())
                .addUserMessage(json.writeValueAsString(input));
        thinking(b, model);   // 짧은 추출이라 생각 토큰이 지연·max_tokens 를 먹지 않게
        return b.build();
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
        properties.put("types", Map.of("type", "array", "items", Map.of("type", "string", "enum",
                java.util.Arrays.stream(SearchVocabulary.EventKind.values()).map(Enum::name).toList())));
        properties.put("subjects", Map.of("type", "array", "items", Map.of("type", "string", "enum",
                java.util.Arrays.stream(SearchVocabulary.Subject.values()).map(SearchVocabulary.Subject::wire).toList())));
        Map<String, Object> place = new LinkedHashMap<>();
        place.put("type", "object");
        place.put("properties", Map.of(
                "furniture", Map.of("type", "string", "enum",
                        SearchVocabulary.FURNITURE.stream().map(SearchVocabulary.Furniture::key).toList()),
                "relation", Map.of("anyOf", List.of(Map.of("type", "string", "enum",
                        java.util.Arrays.stream(SearchVocabulary.Relation.values()).map(Enum::name).toList()),
                        Map.of("type", "null")))));
        place.put("required", List.of("furniture", "relation"));
        place.put("additionalProperties", false);
        properties.put("places", Map.of("type", "array", "items", place));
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
        // 종류·주체·위치: 받은 값 그대로 담는다 — 목록 밖 값은 검증기(V7)가 버린다(모르는 가구 이름은 id -1 로)
        List<String> types = strings(n.get("types"));
        List<String> subjects = strings(n.get("subjects"));
        List<ParsedQuery.Place> places = new ArrayList<>();
        JsonNode pl = n.get("places");
        if (pl != null && pl.isArray()) {
            for (JsonNode x : pl) {
                if (x == null || !x.isObject()) {
                    continue;
                }
                int classId = SearchVocabulary.furnitureByKey(enumText(x.get("furniture")))
                        .map(SearchVocabulary.Furniture::classId).orElse(-1);
                places.add(new ParsedQuery.Place(classId, enumText(x.get("relation"))));
            }
        }
        try {
            return new ParsedQuery(from, to, hours, text(n.get("text")), people, mode, types, subjects, places);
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

    private static List<String> strings(JsonNode v) {
        List<String> out = new ArrayList<>();
        if (v != null && v.isArray()) {
            v.forEach(x -> {
                if (x != null && x.isString()) {
                    out.add(x.asString());
                }
            });
        }
        return out;
    }

    private static String text(JsonNode v) {
        return v == null || v.isNull() ? null : v.asString();
    }

    /**
     * enum 자리의 값: 문자열이면 그대로, 없음·null 은 null(관계 무관), 그 밖의 모양(숫자·객체·배열)은 어휘 밖 표시 "?" — 검증기(V7)가
     * 그 위치를 버린다. 숫자를 "1" 로 읽어 우연히 맞추거나, 객체에서 예외가 나 해석 전체를 잃지 않게.
     */
    private static String enumText(JsonNode v) {
        if (v == null || v.isNull()) {
            return null;
        }
        return v.isString() ? v.asString() : "?";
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
