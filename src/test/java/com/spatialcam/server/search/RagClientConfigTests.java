package com.spatialcam.server.search;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;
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
            assertThat(p.indexing().chainDelay()).isEqualTo(Duration.ofMillis(150));
        });
    }

    /**
     * reviewer S3: 잘못된 설정 값은 기동을 막는다 — 의존 서비스 상태(기동을 막지 않음, 결정 21번)와 달리 기다려서 고쳐지는 것이
     * 아니고, 그대로 뜨면 바쁜 루프(retry-base=0)나 처리 불능(batch-size=0)이 조용히 생긴다.
     */
    @ParameterizedTest
    @ValueSource(strings = {
            "spatialcam.rag.indexing.retry-base=0s",
            "spatialcam.rag.indexing.retry-base=-1s",
            "spatialcam.rag.indexing.retry-base=1ns",        // 0 보다 크지만 ms 로 내리면 0 → 바쁜 루프
            "spatialcam.rag.indexing.retry-base=999us",
            "spatialcam.rag.indexing.batch-size=0",
            "spatialcam.rag.indexing.retry-max=1s",          // 기본 retry-base 5s 보다 작음
            "spatialcam.rag.indexing.sweep-interval=0s",
            "spatialcam.rag.indexing.sweep-interval=1ns",    // 스케줄러가 0 ms 로 내린다
            "spatialcam.rag.indexing.chain-delay=-1ms",
            "spatialcam.rag.indexing.chain-delay=31s",       // 기본 sweep-interval 30s 보다 큼 — 간격 동안 sweep·알림이 미뤄진다
            "spatialcam.rag.indexing.chain-delay=300000000d", // toNanos() overflow 값 — 이어 붙이기가 조용히 꺼지지 않게 기동에서 거른다
            "spatialcam.rag.indexing.max-dimension-mismatches=0",
            "spatialcam.rag.max-attempts=0"
    })
    void invalidSettingsFailTheStartup(String setting) {
        String key = setting.substring(0, setting.indexOf('='));
        runner.withPropertyValues(setting).run(ctx -> assertThat(ctx).getFailure()
                .rootCause()                                  // 다른 이유(바인딩 형식 오류 등)로 실패한 것이 아님을 확인
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(key));
    }

    @Test
    void oneMillisecondIsTheSmallestInterval() {
        runner.withPropertyValues("spatialcam.rag.indexing.retry-base=1ms", "spatialcam.rag.indexing.sweep-interval=1ms",
                        "spatialcam.rag.indexing.chain-delay=1ms")
                .run(ctx -> assertThat(ctx).hasNotFailed());
    }

    @Test
    void chainDelayEqualToTheSweepIntervalIsAllowed() {
        runner.withPropertyValues("spatialcam.rag.indexing.sweep-interval=2s", "spatialcam.rag.indexing.chain-delay=2s")
                .run(ctx -> assertThat(ctx).hasNotFailed());
    }

    /**
     * 사용자 결정(2026-12-01, rag_design 2절 21번): 설정 값 검증은 rag.enabled 와 무관하게 돈다 — 잘못된 값은 RAG 를 켜는 날이
     * 아니라 지금 드러나는 게 낫다. 앱은 {@code @ConfigurationPropertiesScan} 으로 RagProperties 를 항상 바인딩하므로 같은
     * 등록 방식으로 확인한다.
     */
    @Test
    void invalidSettingsFailTheStartupEvenWhenRagIsDisabled() {
        new ApplicationContextRunner()
                .withUserConfiguration(Scanned.class)
                .withPropertyValues("spatialcam.rag.enabled=false", "spatialcam.rag.indexing.retry-base=0s")
                .run(ctx -> assertThat(ctx).getFailure().rootCause()
                        .isInstanceOf(IllegalArgumentException.class)
                        .hasMessageContaining("spatialcam.rag.indexing.retry-base"));
    }

    /** ServerApplication 과 같은 등록 방식(스캔) — 이 패키지의 @ConfigurationProperties 를 조건 없이 바인딩한다. */
    @Configuration(proxyBeanMethods = false)
    @ConfigurationPropertiesScan(basePackageClasses = RagProperties.class)
    static class Scanned {
    }

    @Test
    void zeroChainDelayIsAllowed() {
        runner.withPropertyValues("spatialcam.rag.indexing.chain-delay=0ms").run(ctx -> assertThat(ctx).hasNotFailed());
    }
}
