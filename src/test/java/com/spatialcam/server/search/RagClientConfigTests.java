package com.spatialcam.server.search;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;

import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;

/**
 * rag.enabled 에 따른 클라이언트 bean 유무와 설정 바인딩. 켜져 있어도 bean 을 만들 때 연결하지 않는다 — 의존 서비스가 없어도
 * 컨텍스트가 뜬다(결정 A). 기존 테스트 전체는 기본값(false)으로 Qdrant·임베딩 없이 돈다.
 */
class RagClientConfigTests {

    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties(RagProperties.class)
    static class Props {
    }

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(Props.class, RagClientConfig.class);

    @Test
    void disabledByDefaultMeansNoClients() {
        runner.run(ctx -> {
            assertThat(ctx).hasNotFailed();
            assertThat(ctx).doesNotHaveBean(EmbeddingClient.class).doesNotHaveBean(QdrantClient.class)
                    .doesNotHaveBean(RagStatus.class);
            assertThat(ctx.getBean(RagProperties.class).enabled()).isFalse();
        });
    }

    /** 워커는 저장소 bean 들이 있어도 rag.enabled=false 면 만들어지지 않는다(그래서 기존 테스트는 Qdrant 없이 돈다). */
    @Test
    void indexingWorkerExistsOnlyWhenEnabled() {
        new ApplicationContextRunner()
                .withUserConfiguration(Props.class, RagClientConfig.class, IndexingWorker.class)
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    assertThat(ctx).doesNotHaveBean(IndexingWorker.class);
                });
    }

    @Test
    void enabledCreatesClientsWithoutConnecting() {
        // 아무것도 듣고 있지 않은 주소 — 만들 때 연결하면 여기서 실패한다
        runner.withPropertyValues("spatialcam.rag.enabled=true",
                        "spatialcam.rag.embedding.url=http://127.0.0.1:9",
                        "spatialcam.rag.qdrant.url=http://127.0.0.1:9",
                        "spatialcam.rag.qdrant.alias=events-test")
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    assertThat(ctx).hasSingleBean(EmbeddingClient.class).hasSingleBean(QdrantClient.class);
                    assertThat(ctx.getBean(QdrantClient.class).alias()).isEqualTo("events-test");
                });
    }

    @Test
    void timeoutsHaveExplicitDefaults() {
        runner.run(ctx -> {
            RagProperties p = ctx.getBean(RagProperties.class);
            assertThat(p.embedding().connectTimeout()).isEqualTo(Duration.ofSeconds(1));
            assertThat(p.embedding().queryTimeout()).isEqualTo(Duration.ofMillis(1500));
            assertThat(p.embedding().indexTimeout()).isEqualTo(Duration.ofSeconds(10));
            assertThat(p.qdrant().connectTimeout()).isEqualTo(Duration.ofSeconds(1));
            assertThat(p.qdrant().readTimeout()).isEqualTo(Duration.ofSeconds(3));
            assertThat(p.qdrant().alias()).isEqualTo("events");
            assertThat(p.evalMode()).isFalse();
            assertThat(p.maxAttempts()).isEqualTo(5);
            assertThat(p.indexing().sweepInterval()).isEqualTo(Duration.ofSeconds(30));
            assertThat(p.indexing().batchSize()).isEqualTo(32);
            assertThat(p.indexing().retryMax()).isEqualTo(Duration.ofMinutes(10));
        });
    }
}
