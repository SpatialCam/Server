package com.spatialcam.server.search;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 임베딩·Qdrant 클라이언트는 {@code spatialcam.rag.enabled=true} 일 때만 만든다. 꺼져 있으면(기본) bean 이 없으므로
 * 의존 서비스 없이 기동하고, 이 bean 을 쓰는 쪽(인덱싱 워커·검색, 단위 5·7)도 같은 조건으로 묶는다.
 * 만들 때 연결하지 않는다 — 켜져 있어도 의존 서비스가 없으면 기동은 되고 호출 시점에 실패한다(결정 A).
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "spatialcam.rag", name = "enabled", havingValue = "true")
public class RagClientConfig {

    @Bean
    EmbeddingClient embeddingClient(RagProperties properties) {
        return EmbeddingClient.create(properties.embedding());
    }

    @Bean
    QdrantClient qdrantClient(RagProperties properties) {
        return QdrantClient.create(properties.qdrant());
    }

    @Bean
    RagStatus ragStatus() {
        return new RagStatus();
    }
}
