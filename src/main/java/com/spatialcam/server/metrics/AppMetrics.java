package com.spatialcam.server.metrics;

import java.time.Duration;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.DistributionSummary;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.composite.CompositeMeterRegistry;

import org.springframework.stereotype.Component;

/**
 * 이 서버가 직접 만드는 지표(검색 단계·수신·SSE·인덱싱). 이름은 모두 {@code spatialcam.} 으로 시작한다.
 *
 * <p><b>태그 규칙</b>(MetricsConfig 와 같은 원칙): 태그 값은 <b>enum 상수만</b> 받는다 — 시그니처가 {@code Enum<?>} 라 요청에서 온
 * 문자열(카메라·이벤트 id, 검색어, 사용자 이름)이 태그가 될 길이 없다. 값은 소문자 상수 이름(STORED → stored).
 *
 * <p>업무 코드에서는 이 클래스만 부른다. 테스트·Spring 밖에서 만든 객체는 {@link #NOOP}(아무 데도 기록하지 않음)을 쓴다.
 */
@Component
public class AppMetrics {

    /** 수신 종류: 엣지 이벤트(SendMetadata), 이벤트 클립, 연속 녹화 조각(StreamVideoClip). */
    public enum IngestKind { EVENT, CLIP, SEGMENT }

    /**
     * 수신 결과. STORED = 새로 저장, DUPLICATE = 재전송(이미 있음, ack), REJECTED = 거부(형식·권한 — 엣지 dead-letter),
     * FAILED = 서버 쪽 일시·결정적 실패(UNAVAILABLE·UNKNOWN), ABORTED = 클라이언트가 스트림을 끊음.
     */
    public enum IngestResult { STORED, DUPLICATE, REJECTED, FAILED, ABORTED }

    /** 검색 한 번의 결과. */
    public enum SearchOutcome { RESULTS, NO_MATCH, INVALID, DISABLED, UNAVAILABLE, BUSY, ERROR }

    /** 인덱싱 한 건의 결과(IndexingWorker 의 장부 갱신과 같은 지점). */
    public enum IndexingResult { TEXT_INDEXED, IMAGE_INDEXED, IMAGE_SKIPPED, FAILED, POSTPONED, GAVE_UP }

    /** 아무 데도 기록하지 않는 인스턴스 — 자식 없는 CompositeMeterRegistry 는 모든 기록을 버린다. */
    public static final AppMetrics NOOP = new AppMetrics(new CompositeMeterRegistry());

    static final String INGEST = "spatialcam.ingest";
    static final String INGEST_BYTES = "spatialcam.ingest.bytes";
    static final String SEARCH = "spatialcam.search";
    static final String SEARCH_STAGE = "spatialcam.search.stage";
    static final String SEARCH_INTERPRETER = "spatialcam.search.interpreter";
    static final String INDEXING = "spatialcam.rag.indexing";

    private final MeterRegistry registry;

    public AppMetrics(MeterRegistry registry) {
        this.registry = registry;
    }

    public void ingest(IngestKind kind, IngestResult result) {
        Counter.builder(INGEST).description("Edge uploads by kind and result")
                .tag("kind", tag(kind)).tag("result", tag(result)).register(registry).increment();
    }

    /** 저장된 업로드의 크기(클립·조각). */
    public void ingestBytes(IngestKind kind, long bytes) {
        DistributionSummary.builder(INGEST_BYTES).description("Stored upload sizes").baseUnit("bytes")
                .tag("kind", tag(kind)).register(registry).record(bytes);
    }

    /** 검색 한 번 전체(검증부터 응답 항목까지). 백분위 계산용 히스토그램을 함께 낸다(시리즈 수: 결과 종류 × 버킷). */
    public void search(SearchOutcome outcome, long nanos) {
        Timer.builder(SEARCH).description("Search requests end to end")
                .tag("outcome", tag(outcome))
                .publishPercentileHistogram().minimumExpectedValue(Duration.ofMillis(1)).maximumExpectedValue(Duration.ofSeconds(10))
                .register(registry).record(nanos, TimeUnit.NANOSECONDS);
    }

    /** 검색 구간 하나(SearchService.Stage). 성공한 검색의 구간만 기록한다. */
    public void searchStage(Enum<?> stage, long nanos) {
        Timer.builder(SEARCH_STAGE).description("Time spent in each search stage")
                .tag("stage", tag(stage))
                .publishPercentileHistogram().minimumExpectedValue(Duration.ofMillis(1)).maximumExpectedValue(Duration.ofSeconds(10))
                .register(registry).record(nanos, TimeUnit.NANOSECONDS);
    }

    /** 검색어 해석기(rule·llm·fallback)와 fallback 사유. 사유가 없으면 "none". */
    public void interpreter(Enum<?> source, Enum<?> fallbackReason) {
        Counter.builder(SEARCH_INTERPRETER).description("Search query interpretations by source")
                .tag("source", tag(source)).tag("reason", fallbackReason == null ? "none" : tag(fallbackReason))
                .register(registry).increment();
    }

    public void indexing(IndexingResult result) {
        Counter.builder(INDEXING).description("Indexing ledger updates by result")
                .tag("result", tag(result)).register(registry).increment();
    }

    /**
     * 값을 그때그때 읽는 게이지(태그 없음). 같은 이름을 다시 등록하면 처음 것이 남는다(Micrometer 규칙).
     *
     * @param value 긁을 때마다 불린다 — 가볍고 예외 없는 읽기만(메모리의 카운터·크기). DB 조회 금지.
     */
    public void gauge(String name, String description, Supplier<Number> value) {
        // strongReference: 람다는 다른 곳에서 참조하지 않으므로 약한 참조면 GC 뒤 NaN 이 된다
        Gauge.builder(name, value).strongReference(true).description(description).register(registry);
    }

    /**
     * 누적 값을 긁을 때 읽는 카운터(예: 버려진 신호 수).
     *
     * @param owner 값을 가진 오래 사는 객체(빈의 필드 등) — Micrometer 는 약한 참조로 잡으므로 람다가 아니라 그 객체를 넘긴다
     */
    public <T> void counterFunction(String name, String description, T owner, java.util.function.ToDoubleFunction<T> value) {
        io.micrometer.core.instrument.FunctionCounter.builder(name, owner, value).description(description).register(registry);
    }

    private static String tag(Enum<?> value) {
        return value.name().toLowerCase(Locale.ROOT);
    }
}
