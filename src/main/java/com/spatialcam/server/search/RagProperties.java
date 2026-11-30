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
 */
@ConfigurationProperties("spatialcam.rag")
public record RagProperties(
        @DefaultValue("false") boolean enabled,
        @DefaultValue("false") boolean evalMode,
        @DefaultValue("5") int maxAttempts,
        @DefaultValue Embedding embedding,
        @DefaultValue Qdrant qdrant,
        @DefaultValue Indexing indexing) {

    /**
     * 인덱싱 워커(rag_design 9.3).
     *
     * @param startDelay    기동 후 첫 sweep 까지 — 서버 기동을 늦추지 않게
     * @param sweepInterval 정확성을 보장하는 주기 sweep (알림이 유실돼도 이 주기 안에 수렴)
     * @param batchSize     한 번에 처리할 이벤트 수 (임베딩 서비스 요청 1건의 문장 수 — 서비스 상한 64 이하)
     * @param retryBase     실패 backoff 의 첫 대기. n 번째 실패 = retryBase × 2^(n−1)
     * @param retryMax      backoff 상한 (이벤트별 · 워커 전체 공통)
     * @param maxDimensionMismatches 임베딩 차원 ≠ Qdrant 컬렉션 차원이 <b>연속</b> 이만큼 나오면 RAG 를 끈다. 그 전까지는 의존
     *                      장애처럼 워커 전체 backoff 로 재시도 — 그 사이 임베딩 서비스를 맞는 모델로 되돌리면 자동 복구.
     *                      max-attempts(이벤트 고유 실패)와 따로 둔다: 같은 숫자여도 대상(이벤트 vs 서비스 설정)이 다르다
     */
    public record Indexing(
            @DefaultValue("3s") Duration startDelay,
            @DefaultValue("30s") Duration sweepInterval,
            @DefaultValue("32") int batchSize,
            @DefaultValue("5s") Duration retryBase,
            @DefaultValue("10m") Duration retryMax,
            @DefaultValue("5") int maxDimensionMismatches) {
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
