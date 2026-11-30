package com.spatialcam.server.search;

import java.net.URI;
import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * RAG 설정 ({@code spatialcam.rag.*}, application.properties 의 RAG 절).
 *
 * @param enabled  자연어 검색·인덱싱. false(기본)면 임베딩·Qdrant 클라이언트 bean 을 만들지 않는다 — 의존 서비스 없이 기동
 * @param evalMode 평가 서버 전용: /api/search 의 referenceTime 허용(rag_design 2절 18번)
 */
@ConfigurationProperties("spatialcam.rag")
public record RagProperties(
        @DefaultValue("false") boolean enabled,
        @DefaultValue("false") boolean evalMode,
        @DefaultValue Embedding embedding,
        @DefaultValue Qdrant qdrant) {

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
