package com.spatialcam.server.search;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

import com.spatialcam.server.search.IndexingFailures.Kind;
import com.spatialcam.server.search.RagDependencyException.Reason;

/** 실패 분류 표(IndexingFailures javadoc)를 그대로 고정한다. */
class IndexingFailuresTests {

    @Test
    void noResponseIsAnOutage() {
        assertThat(kind(new RagDependencyException("embedding", "embed-text", Reason.IO, "ResourceAccessException")))
                .isEqualTo(Kind.DEPENDENCY);
        assertThat(kind(new RagDependencyException("qdrant", "upsert", Reason.IO, "ResourceAccessException")))
                .isEqualTo(Kind.DEPENDENCY);
    }

    @Test
    void unavailableTimeoutThrottleAndAuthAreOutages() {
        for (int s : new int[] {502, 503, 504, 501, 507, 408, 429, 401, 403}) {
            assertThat(kind(http("embedding", s))).as("embedding %d", s).isEqualTo(Kind.DEPENDENCY);
            assertThat(kind(http("qdrant", s))).as("qdrant %d", s).isEqualTo(Kind.DEPENDENCY);
        }
    }

    @Test
    void http500IsSuspectedUntilComparedWithOtherEvents() {
        assertThat(kind(http("embedding", 500))).isEqualTo(Kind.SUSPECT);
        assertThat(kind(http("qdrant", 500))).isEqualTo(Kind.SUSPECT);
    }

    @Test
    void notFoundDependsOnTheService() {
        assertThat(kind(http("qdrant", 404))).isEqualTo(Kind.REINITIALIZE);    // 컬렉션·alias 없음
        assertThat(kind(http("embedding", 404))).isEqualTo(Kind.DEPENDENCY);   // 주소 설정 문제
        assertThatThrownBy(() -> IndexingFailures.classify(new RagDependencyException.PointNotFound("update-vectors")))
                .isInstanceOf(IllegalArgumentException.class);                 // 리셋으로 처리, 분류 대상 아님
    }

    @Test
    void rejectedInputAndUnreadableResponsesAreTheEventsFault() {
        for (int s : new int[] {400, 413, 422}) {
            assertThat(kind(http("embedding", s))).as("%d", s).isEqualTo(Kind.EVENT);
            assertThat(kind(http("qdrant", s))).as("%d", s).isEqualTo(Kind.EVENT);
        }
        assertThat(kind(new RagDependencyException("embedding", "embed-text", Reason.MALFORMED, "malformed response")))
                .isEqualTo(Kind.EVENT);
    }

    private static RagDependencyException http(String service, int status) {
        return new RagDependencyException(service, "op", status);
    }

    private static Kind kind(RagDependencyException e) {
        return IndexingFailures.classify(e);
    }
}
