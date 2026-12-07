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

import lombok.extern.slf4j.Slf4j;

/**
 * 이 서버가 직접 만드는 지표(검색 단계·수신·SSE·인덱싱). 이름은 모두 {@code spatialcam.} 으로 시작한다.
 *
 * <p><b>태그 규칙</b>(MetricsConfig 와 같은 원칙): 태그 값은 <b>enum 상수만</b> 받는다 — 시그니처가 {@code Enum<?>} 라 요청에서 온
 * 문자열(카메라·이벤트 id, 검색어, 사용자 이름)이 태그가 될 길이 없다. 값은 소문자 상수 이름(STORED → stored).
 *
 * <p>업무 코드에서는 이 클래스만 부른다. 테스트·Spring 밖에서 만든 객체는 {@link #NOOP}(아무 데도 기록하지 않음)을 쓴다.
 *
 * <p><b>기록 실패는 업무를 막지 않는다</b>: 모든 public 메서드는 지표 쪽 예외를 여기서 삼키고 로그만 남긴다(지표 이름마다 처음 한 번 WARN, 이후 DEBUG.
 * 게이지·함수 카운터 등록 실패는 한 번뿐인 일이라 늘 WARN). 잡는 범위는 RuntimeException 만이다 — Error(OOM 등)는 그대로 올라간다.
 * 부르는 곳이 커밋 뒤·ack 앞(클립 수신)이나 finally(검색)라, 던지면 저장된 클립에 실패 응답이 가거나 검색 결과·원래 예외가 덮인다.
 */
@Slf4j
@Component
public class AppMetrics {

    /** 수신 종류: 엣지 이벤트(SendMetadata), 이벤트 클립, 연속 녹화 조각(StreamVideoClip). */
    public enum IngestKind { EVENT, CLIP, SEGMENT }

    /**
     * 수신 결과. STORED = 새로 저장, DUPLICATE = 재전송(이미 있음, ack), REJECTED = 거부(형식·권한 — 엣지가 dead-letter 하거나 보관),
     * FAILED = 서버 쪽 일시·결정적 실패(UNAVAILABLE·UNKNOWN), ABORTED = 클라이언트가 스트림을 끊음.
     *
     * <p>REJECTED 는 gRPC 상태 INVALID_ARGUMENT·PERMISSION_DENIED·UNAUTHENTICATED 전부(이벤트·클립·조각 같은 정의).
     * {@code kind=event,result=failed} 는 나오지 않는다 — 이벤트 저장 중 서버 쪽 예외는 전역 gRPC 처리로 가므로
     * {@code grpc_server_seconds_count{grpc_status_code=…}} 로 본다. ABORTED 도 스트림(클립·조각)에만 있다.
     */
    public enum IngestResult {
        STORED, DUPLICATE, REJECTED, FAILED, ABORTED,
        /** 사용자가 지운 이벤트·클립의 재전송 — 저장하지 않고 받은 것으로 응답했다(V23). */
        DELETED
    }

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
    /** WARN 을 이미 남긴 지표 이름(이름 수는 이 클래스의 상수 몇 개뿐이라 유한하다). */
    private final java.util.Set<String> warned = java.util.concurrent.ConcurrentHashMap.newKeySet();

    public AppMetrics(MeterRegistry registry) {
        this.registry = registry;
    }

    public void ingest(IngestKind kind, IngestResult result) {
        try {
            Counter.builder(INGEST).description("Edge uploads by kind and result")
                    .tag("kind", tag(kind)).tag("result", tag(result)).register(registry).increment();
        } catch (RuntimeException e) {
            failed(INGEST, e);
        }
    }

    /** 받아들인 업로드의 크기(클립·조각 — 새로 저장과 재전송 모두. 재전송도 바이트를 받았다). */
    public void ingestBytes(IngestKind kind, long bytes) {
        try {
            DistributionSummary.builder(INGEST_BYTES).description("Accepted upload sizes (stored or retransmitted)").baseUnit("bytes")
                    .tag("kind", tag(kind)).register(registry).record(bytes);
        } catch (RuntimeException e) {
            failed(INGEST_BYTES, e);
        }
    }

    /** 검색 한 번 전체(검증부터 응답 항목까지). 백분위 계산용 히스토그램을 함께 낸다(시리즈 수: 결과 종류 × 버킷). */
    public void search(SearchOutcome outcome, long nanos) {
        try {
            Timer.builder(SEARCH).description("Search requests end to end")
                    .tag("outcome", tag(outcome))
                    .publishPercentileHistogram().minimumExpectedValue(Duration.ofMillis(1)).maximumExpectedValue(Duration.ofSeconds(10))
                    .register(registry).record(nanos, TimeUnit.NANOSECONDS);
        } catch (RuntimeException e) {
            failed(SEARCH, e);
        }
    }

    /** 검색 구간 하나(SearchService.Stage). 성공한 검색의 구간만 기록한다. */
    public void searchStage(Enum<?> stage, long nanos) {
        try {
            Timer.builder(SEARCH_STAGE).description("Time spent in each search stage")
                    .tag("stage", tag(stage))
                    .publishPercentileHistogram().minimumExpectedValue(Duration.ofMillis(1)).maximumExpectedValue(Duration.ofSeconds(10))
                    .register(registry).record(nanos, TimeUnit.NANOSECONDS);
        } catch (RuntimeException e) {
            failed(SEARCH_STAGE, e);
        }
    }

    /** 검색어 해석기(rule·llm·fallback)와 fallback 사유. 사유가 없으면 "none". */
    public void interpreter(Enum<?> source, Enum<?> fallbackReason) {
        try {
            Counter.builder(SEARCH_INTERPRETER).description("Search query interpretations by source")
                    .tag("source", tag(source)).tag("reason", fallbackReason == null ? "none" : tag(fallbackReason))
                    .register(registry).increment();
        } catch (RuntimeException e) {
            failed(SEARCH_INTERPRETER, e);
        }
    }

    public void indexing(IndexingResult result) {
        try {
            Counter.builder(INDEXING).description("Indexing ledger updates by result")
                    .tag("result", tag(result)).register(registry).increment();
        } catch (RuntimeException e) {
            failed(INDEXING, e);
        }
    }

    /**
     * 값을 그때그때 읽는 게이지(태그 없음). 같은 이름을 다시 등록하면 처음 것이 남는다(Micrometer 규칙).
     *
     * @param value 긁을 때마다 불린다 — 가볍고 예외 없는 읽기만(메모리의 카운터·크기). DB 조회 금지.
     */
    public void gauge(String name, String description, Supplier<Number> value) {
        try {
            // strongReference: 람다는 다른 곳에서 참조하지 않으므로 약한 참조면 GC 뒤 NaN 이 된다
            Gauge.builder(name, value).strongReference(true).description(description).register(registry);
        } catch (RuntimeException e) {
            registrationFailed(name, e);
        }
    }

    /**
     * 누적 값을 긁을 때 읽는 카운터(예: 버려진 신호 수).
     *
     * @param owner 값을 가진 오래 사는 객체(빈의 필드 등) — Micrometer 는 약한 참조로 잡으므로 람다가 아니라 그 객체를 넘긴다
     */
    public <T> void counterFunction(String name, String description, T owner, java.util.function.ToDoubleFunction<T> value) {
        try {
            io.micrometer.core.instrument.FunctionCounter.builder(name, owner, value).description(description).register(registry);
        } catch (RuntimeException e) {
            registrationFailed(name, e);
        }
    }

    /** 지표 쪽 실패 — 업무로 넘기지 않는다. 같은 원인이 반복돼 로그가 넘치지 않게 지표 이름마다 처음 한 번만 WARN. */
    private void failed(String meter, RuntimeException e) {
        if (warned.add(meter)) {
            log.warn("metric {} could not be recorded (further failures at DEBUG): {}", meter, e.toString());
        } else {
            log.debug("metric {} could not be recorded: {}", meter, e.toString());
        }
    }

    /** 등록은 기동 때 한 번 — 실패하면 그 지표는 끝까지 없으므로 늘 WARN. */
    private static void registrationFailed(String meter, RuntimeException e) {
        log.warn("metric {} could not be registered: {}", meter, e.toString());
    }

    private static String tag(Enum<?> value) {
        return value.name().toLowerCase(Locale.ROOT);
    }
}
