package com.spatialcam.server.search;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.content;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.jsonPath;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withRawStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import com.spatialcam.server.search.QdrantClient.SearchFilter;

/**
 * Qdrant HTTP 계약 중 실제 서버로 재현하기 어려운 것 — api-key 헤더, 오류 메시지에 key·본문이 없음, 404 분류.
 * 실제 동작(보존·멱등·필터)은 {@link QdrantClientTests}(Testcontainers).
 */
class QdrantClientHttpTests {

    private static final String KEY = "secret-key-123";

    @Test
    void apiKeyIsSentAsHeaderButNeverAppearsInErrors() {
        RestClient.Builder builder = RestClient.builder().baseUrl("http://qdrant.test").defaultHeader("api-key", KEY);
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        QdrantClient client = new QdrantClient(builder.build(), "events");
        server.expect(requestTo("http://qdrant.test/collections/events/points/delete?wait=true"))
                .andExpect(method(HttpMethod.POST)).andExpect(header("api-key", KEY))
                .andRespond(withRawStatus(500).contentType(MediaType.APPLICATION_JSON)
                        .body("{\"status\":{\"error\":\"boom api-key=" + KEY + "\"}}"));

        assertThatThrownBy(() -> client.delete("e-1"))
                .isInstanceOfSatisfying(RagDependencyException.class, e -> {
                    assertThat(e.getMessage()).isEqualTo("qdrant delete failed: HTTP 500").doesNotContain(KEY);
                    assertThat(e.getCause()).isNull();
                });
        server.verify();
    }

    @Test
    void missingPointIsDistinguishedFromMissingCollection() {
        RestClient.Builder builder = RestClient.builder().baseUrl("http://qdrant.test");
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        QdrantClient client = new QdrantClient(builder.build(), "events");
        String point = QdrantClient.pointId("e-1").toString();
        server.expect(requestTo("http://qdrant.test/collections/events/points/vectors?wait=true"))
                .andExpect(method(HttpMethod.PUT))
                .andExpect(jsonPath("$.points[0].id").value(point))
                .andExpect(jsonPath("$.points[0].vector.frame[1]").value(1.0))
                .andRespond(withRawStatus(404).contentType(MediaType.APPLICATION_JSON)
                        .body("{\"status\":{\"error\":\"Not found: No point with id " + point + " found\"},\"time\":0.001}"));
        server.expect(requestTo("http://qdrant.test/collections/events/points/vectors?wait=true"))
                .andRespond(withRawStatus(404).contentType(MediaType.APPLICATION_JSON)
                        .body("{\"status\":{\"error\":\"Not found: Collection `events` doesn't exist!\"},\"time\":0.001}"));

        assertThatThrownBy(() -> client.updateVectors("e-1", Map.of("frame", new float[] {0f, 1f})))
                .isInstanceOf(RagDependencyException.PointNotFound.class)
                .hasMessage("qdrant update-vectors failed: HTTP 404");
        assertThatThrownBy(() -> client.updateVectors("e-1", Map.of("frame", new float[] {0f, 1f})))
                .isInstanceOf(RagDependencyException.class)
                .isNotInstanceOf(RagDependencyException.PointNotFound.class);
        server.verify();
    }

    @Test
    void filterAlwaysCarriesTheCameraList() {
        RestClient.Builder builder = RestClient.builder().baseUrl("http://qdrant.test");
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        QdrantClient client = new QdrantClient(builder.build(), "events");
        server.expect(requestTo("http://qdrant.test/collections/events/points/count"))
                .andExpect(content().json("""
                        {"exact":true,"filter":{"must":[
                          {"key":"camera_id","match":{"any":["cam-1"]}},
                          {"key":"wall_time_ms","range":{"gte":1000,"lt":2000}},
                          {"key":"hour_kst","match":{"any":[23]}}]}}
                        """, true))
                .andRespond(withSuccess("{\"result\":{\"count\":3},\"status\":\"ok\"}", MediaType.APPLICATION_JSON));

        assertThat(client.count(new SearchFilter(Set.of("cam-1"), 1000L, 2000L, Set.of(23), null))).isEqualTo(3);
        server.verify();

        assertThatThrownBy(() -> SearchFilter.cameras(Set.of())).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new SearchFilter(null, null, null, null, null))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void pointIdIsUuidV5() {
        // RFC 4122 / Python uuid.uuid5(NAMESPACE_DNS, "python.org") 와 같은 값 — 알고리즘 검증
        UUID dns = UUID.fromString("6ba7b810-9dad-11d1-80b4-00c04fd430c8");
        assertThat(QdrantClient.uuid5(dns, "python.org")).hasToString("886313e1-3b8a-5372-9b90-0c9aee199e5d");

        UUID id = QdrantClient.pointId("cam-1-1700000000000-ev42");
        assertThat(id.version()).isEqualTo(5);
        assertThat(id.variant()).isEqualTo(2);
        assertThat(QdrantClient.pointId("cam-1-1700000000000-ev42")).isEqualTo(id);
        assertThat(QdrantClient.pointId("cam-1-1700000000000-ev43")).isNotEqualTo(id);
    }

    @Test
    void hourKstIsSeoulTime() {
        QdrantClient.IndexPoint p = QdrantClient.IndexPoint.of("e-1", "cam-1",
                java.time.Instant.parse("2026-11-20T15:30:00Z"), 2, 0, "e-1");   // = 11/21 00:30 KST
        assertThat(p.hourKst()).isZero();
        assertThat(p.wallTimeMs()).isEqualTo(java.time.Instant.parse("2026-11-20T15:30:00Z").toEpochMilli());
    }

    @Test
    void qdrantPropertiesHideTheKey() {
        RagProperties.Qdrant q = new RagProperties.Qdrant(java.net.URI.create("http://q:6333"), KEY, "events",
                java.time.Duration.ofSeconds(1), java.time.Duration.ofSeconds(3));
        assertThat(q.toString()).doesNotContain(KEY).contains("***");
    }
}
