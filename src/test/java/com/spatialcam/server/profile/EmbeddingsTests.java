package com.spatialcam.server.profile;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import java.time.Instant;
import java.util.List;

import org.junit.jupiter.api.Test;

/** 대표 임베딩(평균 방향) 단위 테스트 — DB 없이. */
class EmbeddingsTests {

    @Test
    void resultIsUnitLengthAverageDirection() {
        float[] mean = Embeddings.meanDirection(List.of(u(1, 0), u(0, 1)));

        assertThat(Embeddings.norm(mean)).isCloseTo(1.0, within(1e-6));
        assertThat(mean[0]).isCloseTo(mean[1], within(1e-6f));   // 45°
    }

    @Test
    void magnitudeDoesNotWeightTheAverage() {
        // 크기 10 짜리가 크기 1 짜리를 압도하면 안 된다 — 비교는 방향(cos)만 본다
        float[] mean = Embeddings.meanDirection(List.of(u(10, 0), u(0, 1)));

        assertThat(mean[0]).isCloseTo(mean[1], within(1e-6f));
    }

    @Test
    void emptyAndMismatchedDimensionsAreSkipped() {
        float[] mean = Embeddings.meanDirection(List.of(u(), u(3, 4), u(1, 2, 3)));

        assertThat(mean).hasSize(2);
        assertThat(mean[0]).isCloseTo(0.6f, within(1e-6f));
        assertThat(mean[1]).isCloseTo(0.8f, within(1e-6f));
    }

    @Test
    void noUsableEmbeddingGivesEmpty() {
        assertThat(Embeddings.meanDirection(List.of(u(), u(0, 0)))).isEmpty();
    }

    private static UnknownCandidate u(float... embedding) {
        return new UnknownCandidate("e", "cam", "unknown-0", Instant.EPOCH, null, embedding, -1f, null, null, null);
    }
}