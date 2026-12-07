package com.spatialcam.server.search;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * 의미 검색의 "정답 없음" 임계 (rag_design 2절 13번, 8.3 — 6-3 B 는 장치만, 값은 6-4 dev 세트로 정한다).
 * {@code spatialcam.rag.threshold.{text,frame,person}} = τ, {@code spatialcam.rag.threshold.relaxed.{…}} = τ′.
 *
 * <ul>
 *   <li>판정: 결과 1위(접기·소유 재확인 뒤)의 <b>신호별 원래 cosine</b> 중 하나라도 그 신호의 임계 이상이면 결과를 보여 주고,
 *       모두 못 넘으면 noMatch(결과 없음). 1위가 나오지 않은 신호는 보지 않는다.</li>
 *   <li>τ′: 시간·사람·종류·주체·위치 조건이 있는 질의 — 조건이 후보를 이미 좁혔으므로 더 낮은 문장 유사도도 받아들인다(8.3,
 *       종류·주체·위치는 검색 조건 필터 12-08).</li>
 *   <li>필터만 질의는 임계가 없다(8.4 — 유사도가 없다).</li>
 *   <li><b>기본 −1</b>(cosine 의 최솟값 = 모두 통과) = 6-2 까지와 같은 동작. 0 이 아닌 이유: 0 이면 1위 cosine 이 음수인 질의가
 *       noMatch 로 바뀐다 — 기본값이 동작을 바꾸지 않게.</li>
 *   <li>기동 시 검증: 모든 값은 −1 ≤ τ ≤ 1(숫자 아님 거부).</li>
 * </ul>
 */
@ConfigurationProperties("spatialcam.rag.threshold")
public record SearchThresholds(
        @DefaultValue("-1") double text,
        @DefaultValue("-1") double frame,
        @DefaultValue("-1") double person,
        @DefaultValue Signals relaxed) {

    /** 모두 통과 — 6-2 까지의 동작. */
    public static final SearchThresholds NONE = new SearchThresholds(-1, -1, -1, new Signals(-1, -1, -1));

    public SearchThresholds {
        check("text", text);
        check("frame", frame);
        check("person", person);
        if (relaxed == null) {
            relaxed = new Signals(-1, -1, -1);
        }
    }

    /** τ. */
    public Signals strict() {
        return new Signals(text, frame, person);
    }

    /** 이 질의에 τ′ 를 쓰는가 — 시간·사람·종류·주체·위치 조건이 있다. */
    public static boolean relaxed(ParsedQuery q) {
        return q.hasTimeCondition() || q.hasPeople() || q.hasEventConditions();
    }

    /** 이 질의에 쓸 임계. */
    public Signals forQuery(ParsedQuery q) {
        return relaxed(q) ? relaxed : strict();
    }

    /**
     * 설정이 어색한 곳(기동 WARN 용 — 거부하지 않는다): 한 묶음 안에서 −1(끔)과 값이 섞임(어떤 신호만 꺼져 그 신호로 항상 통과),
     * τ′ 가 τ 보다 엄격함(조건을 단 질의가 더 자주 noMatch). 없으면 빈 목록.
     */
    public java.util.List<String> oddities() {
        java.util.List<String> out = new java.util.ArrayList<>();
        if (mixed(text, frame, person)) {
            out.add("threshold mixes -1 (off) with values — a signal left at -1 always passes");
        }
        if (mixed(relaxed.text, relaxed.frame, relaxed.person)) {
            out.add("threshold.relaxed mixes -1 (off) with values — a signal left at -1 always passes");
        }
        if (relaxed.text > text || relaxed.frame > frame || relaxed.person > person) {
            out.add("threshold.relaxed is stricter than threshold for some signal — conditioned queries would match less");
        }
        return out;
    }

    private static boolean mixed(double a, double b, double c) {
        long off = java.util.stream.DoubleStream.of(a, b, c).filter(v -> v == -1).count();
        return off > 0 && off < 3;
    }

    /** 신호별 임계 묶음. */
    public record Signals(
            @DefaultValue("-1") double text,
            @DefaultValue("-1") double frame,
            @DefaultValue("-1") double person) {

        public Signals {
            check("relaxed.text", text);
            check("relaxed.frame", frame);
            check("relaxed.person", person);
        }

        /** 신호 이름(QdrantClient.TEXT/FRAME/PERSON)의 임계. 모르는 신호면 1 초과(통과 불가) — 판정에 쓰이지 않게. */
        public double of(String signal) {
            return switch (signal) {
                case QdrantClient.TEXT -> text;
                case QdrantClient.FRAME -> frame;
                case QdrantClient.PERSON -> person;
                default -> Double.POSITIVE_INFINITY;
            };
        }

        /** 1위의 신호별 cosine 중 하나라도 임계 이상인가. */
        public boolean passes(java.util.Map<String, Double> topCosines) {
            return topCosines.entrySet().stream().anyMatch(e -> e.getValue() >= of(e.getKey()));
        }
    }

    private static void check(String name, double v) {
        if (!(v >= -1 && v <= 1)) {   // NaN 도 여기서 걸린다
            throw new IllegalArgumentException("spatialcam.rag.threshold." + name + " must be within [-1, 1], got " + v);
        }
    }
}
