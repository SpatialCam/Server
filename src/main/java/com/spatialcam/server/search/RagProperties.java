package com.spatialcam.server.search;

import java.net.URI;
import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * RAG 설정 ({@code spatialcam.rag.*}, application.properties 의 RAG 절).
 *
 * @param enabled     자연어 검색·인덱싱. false(기본)면 임베딩·Qdrant 클라이언트와 인덱싱 워커 bean 을 만들지 않는다 —
 *                    의존 서비스 없이 기동
 * @param evalMode    평가 서버 전용: /api/search 의 referenceTime 허용(rag_design 2절 18번)
 * @param maxAttempts 한 이벤트의 <b>그 이벤트 고유 실패</b> 허용 횟수. 이만큼 실패하면 자동 재시도에서 빠진다(사용자 결정 5).
 *                    의존 서비스 장애는 세지 않는다({@link IndexingFailures})
 * @param indexing    인덱싱 워커 주기·배치·backoff
 * @param query       검색 질의 임베딩 동시 상한({@link QueryGate})
 */
@ConfigurationProperties("spatialcam.rag")
public record RagProperties(
        @DefaultValue("false") boolean enabled,
        @DefaultValue("false") boolean evalMode,
        @DefaultValue("5") int maxAttempts,
        @DefaultValue Embedding embedding,
        @DefaultValue Qdrant qdrant,
        @DefaultValue Indexing indexing,
        @DefaultValue Query query) {

    /**
     * 설정 값 검증 — 어기면 바인딩이 실패해 서버가 기동하지 않는다. 결정 A·21번의 "기동은 막지 않는다"는 <b>의존 서비스 상태</b>
     * (임베딩·Qdrant 가 없거나 차원이 다름) 이야기이고, 이것은 운영자가 넣은 <b>설정 값 자체가 잘못된</b> 경우다: 고쳐질 때까지
     * 기다릴 대상이 없고, 그대로 뜨면 0 backoff 로 바쁜 루프(retryBase=0)나 처리 불능(batchSize=0)이 조용히 생긴다.
     */
    public RagProperties {
        if (maxAttempts < 1) {
            throw new IllegalArgumentException("spatialcam.rag.max-attempts must be >= 1");
        }
        if (query == null) {
            query = Query.DEFAULTS;
        }
        // CLIP 질의 대기의 deadline 은 요청 시작부터 SearchService.CLIP_QUERY_WAIT_MS 다. 자리 대기(max-wait)와 텍스트 임베딩(최대
        // query-timeout)이 그 안에 들어야 CLIP 벡터를 기다릴 시간이 남는다 — 넘으면 과부하 때 이미지 신호가 조용히 빠지고 text 만 남는다
        if (embedding != null && embedding.queryTimeout() != null
                && query.maxWait().plus(embedding.queryTimeout()).toMillis() > SearchService.CLIP_QUERY_WAIT_MS) {
            throw new IllegalArgumentException("spatialcam.rag.query.max-wait + spatialcam.rag.embedding.query-timeout must be <= "
                    + SearchService.CLIP_QUERY_WAIT_MS + " ms (the CLIP query deadline from the request start)");
        }
    }

    /**
     * 검색 질의 임베딩 bulkhead(6-4 k6 후속, {@link QueryGate}).
     *
     * @param concurrency 동시에 질의 임베딩을 하는 검색 수. 기본 8 = 노트북 실측 처리량(≈ 17 건/s) × 평시 지연(≈ 0.5 s) — 이만큼이면
     *                    줄이 query-timeout 안에서 끝난다. EC2 실측으로 다시 정한다. CLIP 질의 스레드 수도 이 값이다(SearchService)
     * @param maxWait     자리가 없을 때 기다리는 상한(0 = 즉시 거절). max-wait + embedding.query-timeout ≤ CLIP 대기 상한
     *                    ({@code SearchService.CLIP_QUERY_WAIT_MS}, 2 s) — 기본 200 ms + 1.5 s
     */
    public record Query(
            @DefaultValue("8") int concurrency,
            @DefaultValue("200ms") Duration maxWait) {

        static final Query DEFAULTS = new Query(8, Duration.ofMillis(200));

        public Query {
            if (concurrency < 1) {
                throw new IllegalArgumentException("spatialcam.rag.query.concurrency must be >= 1");
            }
            if (maxWait == null || maxWait.isNegative()) {
                throw new IllegalArgumentException("spatialcam.rag.query.max-wait must be >= 0");
            }
        }
    }

    /**
     * 인덱싱 워커(rag_design 9.3).
     *
     * @param startDelay    기동 후 첫 sweep 까지 — 서버 기동을 늦추지 않게
     * @param sweepInterval 정확성을 보장하는 주기 sweep (알림이 유실돼도 이 주기 안에 수렴)
     * @param batchSize     한 번에 처리할 이벤트 수 (임베딩 서비스 요청 1건의 문장 수 — 서비스 상한 64 이하)
     * @param retryBase     실패 backoff 의 첫 대기. n 번째 실패 = retryBase × 2^(n−1). 1 ms 이상(0 이면 실패한
     *                      이벤트가 곧바로 다시 due 에 나와 연속 사이클이 바쁜 루프가 된다)
     * @param retryMax      backoff 상한 (이벤트별 · 워커 전체 공통), retryBase 이상
     * @param maxDimensionMismatches 임베딩 차원 ≠ Qdrant 컬렉션 차원이 <b>연속</b> 이만큼 나오면 인덱싱만 멈춘다. 그 전까지는 의존
     *                      장애처럼 워커 전체 backoff 로 재시도 — 그 사이 임베딩 서비스를 맞는 모델로 되돌리면 자동 복구.
     *                      max-attempts(이벤트 고유 실패)와 따로 둔다: 같은 숫자여도 대상(이벤트 vs 서비스 설정)이 다르다
     * @param chainDelay    백로그를 비울 때 연속 사이클 사이 간격. 임베딩 서비스는 질의·문장 임베딩이 같은 잠금을 쓰므로
     *                      (embedding/app/service.py) 쉬지 않고 이어 붙이면 그동안 검색 질의가 줄을 선다 — 이 간격만큼 질의에
     *                      자리를 내준다(처리량 ↔ 검색 지연 트레이드오프, rag_design 9.3). 0 이면 쉬지 않음
     */
    public record Indexing(
            @DefaultValue("3s") Duration startDelay,
            @DefaultValue("30s") Duration sweepInterval,
            @DefaultValue("32") int batchSize,
            @DefaultValue("5s") Duration retryBase,
            @DefaultValue("10m") Duration retryMax,
            @DefaultValue("5") int maxDimensionMismatches,
            @DefaultValue("150ms") Duration chainDelay,
            @DefaultValue("true") boolean images,
            @DefaultValue("true") boolean personCrop,
            @DefaultValue("8") int imageBatchSize) {

        public Indexing {
            if (batchSize < 1) {
                throw new IllegalArgumentException("spatialcam.rag.indexing.batch-size must be >= 1");
            }
            if (imageBatchSize < 1) {
                throw new IllegalArgumentException("spatialcam.rag.indexing.image-batch-size must be >= 1");
            }
            // 하한은 1 ms — sweep 스케줄러는 ms 로 내려 쓰고(toMillis) 장부 next_attempt_at 은 µs 라, 1 ns 같은 값은
            // "0 보다 큼" 을 통과해도 실제로는 0(바쁜 루프)이 된다
            if (retryBase == null || retryBase.toMillis() < 1) {
                throw new IllegalArgumentException("spatialcam.rag.indexing.retry-base must be >= 1ms");
            }
            if (retryMax == null || retryMax.compareTo(retryBase) < 0) {
                throw new IllegalArgumentException("spatialcam.rag.indexing.retry-max must be >= retry-base");
            }
            if (sweepInterval == null || sweepInterval.toMillis() < 1) {
                throw new IllegalArgumentException("spatialcam.rag.indexing.sweep-interval must be >= 1ms");
            }
            if (maxDimensionMismatches < 1) {
                throw new IllegalArgumentException("spatialcam.rag.indexing.max-dimension-mismatches must be >= 1");
            }
            if (chainDelay == null || chainDelay.isNegative()) {
                throw new IllegalArgumentException("spatialcam.rag.indexing.chain-delay must be >= 0");
            }
            // 간격 동안은 sweep·알림 wake 도 미뤄진다 → 큰 값이면 백필 중 새 이벤트 인덱싱이 그만큼 늦어진다. sweep 주기(정확성
            // 보장 주기)를 넘지 않게 묶는다. 극단 값(toNanos() overflow)도 여기서 걸러 이어 붙이기가 조용히 꺼지지 않게 한다
            if (chainDelay.compareTo(sweepInterval) > 0) {
                throw new IllegalArgumentException(
                        "spatialcam.rag.indexing.chain-delay must be <= spatialcam.rag.indexing.sweep-interval");
            }
        }
    }

    /**
     * 임베딩 서비스(embedding/, 10절). read timeout 은 경로별로 따로 — 질의는 3초 예산 안(1.5 s), 인덱싱은 배치·이미지라 넉넉히.
     *
     * @param url            서비스 주소
     * @param connectTimeout TCP 연결 상한
     * @param queryTimeout   질의 경로(질의 벡터·/health) 응답 상한
     * @param indexTimeout   인덱싱 경로(문장 배치·대표 프레임) 응답 상한
     */
    public record Embedding(
            @DefaultValue("http://127.0.0.1:8000") URI url,
            @DefaultValue("1s") Duration connectTimeout,
            @DefaultValue("1500ms") Duration queryTimeout,
            @DefaultValue("10s") Duration indexTimeout) {
    }

    /**
     * Qdrant(7절) REST.
     *
     * @param url            REST 주소 (6333)
     * @param apiKey         {@code api-key} 헤더. 비면 보내지 않는다. 로그·예외 메시지에 넣지 않는다
     * @param alias          코드가 쓰는 컬렉션 alias (실제 컬렉션은 events_v{n}, 재구축 시 alias 전환)
     * @param connectTimeout TCP 연결 상한
     * @param readTimeout    응답 상한 (쓰기는 wait=true 라 반영까지 포함)
     */
    public record Qdrant(
            @DefaultValue("http://127.0.0.1:6333") URI url,
            String apiKey,
            @DefaultValue("events") String alias,
            @DefaultValue("1s") Duration connectTimeout,
            @DefaultValue("3s") Duration readTimeout) {

        @Override
        public String toString() {
            return "Qdrant[url=" + url + ", alias=" + alias + ", apiKey=" + (apiKey == null || apiKey.isEmpty() ? "none" : "***")
                    + ", connectTimeout=" + connectTimeout + ", readTimeout=" + readTimeout + "]";
        }
    }
}
