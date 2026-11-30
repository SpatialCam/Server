package com.spatialcam.server.search;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.content;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withRawStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.mock.http.client.MockClientHttpRequest;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

/** 임베딩 서비스 HTTP 계약(embedding/app/main.py) — MockRestServiceServer. 문장은 예시. */
class EmbeddingClientTests {

    private static final String SENTENCE = "엄마가 넘어졌다.";

    private MockRestServiceServer server;
    private EmbeddingClient client;

    @BeforeEach
    void setUp() {
        RestClient.Builder builder = RestClient.builder().baseUrl("http://embedding.test");
        server = MockRestServiceServer.bindTo(builder).build();
        client = new EmbeddingClient(builder.build(), builder.build());
    }

    @Test
    void passagesAreSentAsPassageKindAndReturnedInOrder() {
        server.expect(requestTo("http://embedding.test/v1/embed/text")).andExpect(method(HttpMethod.POST))
                .andExpect(content().json("{\"texts\":[\"엄마가 넘어졌다.\",\"아빠가 넘어졌다.\"],\"kind\":\"passage\"}", true))
                .andRespond(withSuccess("""
                        {"model":"e5-small","dim":3,"vectors":[[1,0,0],[0,0.6,0.8]]}
                        """, MediaType.APPLICATION_JSON));

        EmbeddingClient.Vectors v = client.embedPassages(List.of(SENTENCE, "아빠가 넘어졌다."));

        assertThat(v.model()).isEqualTo("e5-small");
        assertThat(v.dim()).isEqualTo(3);
        assertThat(v.vectors()).hasSize(2);
        assertThat(v.vectors().get(1)).containsExactly(0f, 0.6f, 0.8f);
        server.verify();
    }

    @Test
    void queryUsesQueryKindAndClipTextItsOwnEndpoint() {
        server.expect(requestTo("http://embedding.test/v1/embed/text"))
                .andExpect(content().json("{\"texts\":[\"어제 넘어진 사람\"],\"kind\":\"query\"}", true))
                .andRespond(withSuccess("{\"model\":\"e5\",\"dim\":2,\"vectors\":[[0.6,0.8]]}", MediaType.APPLICATION_JSON));
        server.expect(requestTo("http://embedding.test/v1/embed/clip-text"))
                .andExpect(content().json("{\"texts\":[\"빨간 옷\"]}", true))
                .andRespond(withSuccess("{\"model\":\"clip\",\"dim\":2,\"vectors\":[[1,0]]}", MediaType.APPLICATION_JSON));

        assertThat(client.embedQuery("어제 넘어진 사람")).containsExactly(0.6f, 0.8f);
        assertThat(client.embedClipQuery("빨간 옷")).containsExactly(1f, 0f);
        server.verify();
    }

    @Test
    void imageIsMultipartWithBoxesAsJson() {
        server.expect(requestTo("http://embedding.test/v1/embed/image")).andExpect(method(HttpMethod.POST))
                .andExpect(request -> {
                    MockClientHttpRequest r = (MockClientHttpRequest) request;
                    assertThat(r.getHeaders().getContentType().toString()).startsWith("multipart/form-data");
                    String body = r.getBodyAsString();
                    assertThat(body).contains("name=\"image\"", "filename=\"keyframe.jpg\"", "image/jpeg")
                            .contains("name=\"boxes\"", "[[10,20,30,40],[1,2,3,4]]");
                })
                .andRespond(withSuccess("""
                        {"model":"clip","dim":2,"frame":[1,0],"crops":[[0,1],[0.6,0.8]]}
                        """, MediaType.APPLICATION_JSON));

        EmbeddingClient.ImageVectors v = client.embedImage(new byte[] {(byte) 0xFF, (byte) 0xD8},
                List.of(new int[] {10, 20, 30, 40}, new int[] {1, 2, 3, 4}));

        assertThat(v.frame()).containsExactly(1f, 0f);
        assertThat(v.crops()).hasSize(2);
        server.verify();
    }

    @Test
    void healthIsReportedNotJudged() {
        server.expect(requestTo("http://embedding.test/health")).andRespond(withSuccess("""
                {"ready":false,"text":{"model":"e5-small","dim":null},"clip":{"model":"clip-ko","dim":null}}
                """, MediaType.APPLICATION_JSON));
        server.expect(requestTo("http://embedding.test/health")).andRespond(withSuccess("""
                {"ready":true,"text":{"model":"e5-small","dim":384},"clip":{"model":"clip-ko","dim":512}}
                """, MediaType.APPLICATION_JSON));

        assertThat(client.health()).isEqualTo(new EmbeddingClient.Health(false, "e5-small", null, "clip-ko", null));
        assertThat(client.health()).isEqualTo(new EmbeddingClient.Health(true, "e5-small", 384, "clip-ko", 512));
    }

    /** 422 는 입력 문장을 그대로 되돌려 준다 — 예외 메시지에 문장이 들어가면 안 된다(rag_design 12절). */
    @Test
    void errorsCarryOnlyStatusAndOperation() {
        server.expect(requestTo("http://embedding.test/v1/embed/text")).andRespond(withRawStatus(422)
                .contentType(MediaType.APPLICATION_JSON)
                .body("{\"detail\":[{\"type\":\"value_error\",\"input\":[\"" + SENTENCE + "\"]}]}"));

        assertThatThrownBy(() -> client.embedPassages(List.of(SENTENCE)))
                .isInstanceOfSatisfying(RagDependencyException.class, e -> {
                    assertThat(e.getMessage()).isEqualTo("embedding embed-text failed: HTTP 422").doesNotContain("엄마");
                    assertThat(e.status()).isEqualTo(422);
                    assertThat(e.service()).isEqualTo("embedding");
                    assertThat(e.getCause()).isNull();
                });
    }

    @Test
    void loadingServiceIs503() {
        server.expect(requestTo("http://embedding.test/v1/embed/text")).andRespond(withRawStatus(503));

        assertThatThrownBy(() -> client.embedQuery("x"))
                .isInstanceOfSatisfying(RagDependencyException.class, e -> assertThat(e.status()).isEqualTo(503));
    }

    @Test
    void malformedResponsesAreRejected() {
        // 벡터 수가 입력 수와 다름
        server.expect(requestTo("http://embedding.test/v1/embed/text"))
                .andRespond(withSuccess("{\"model\":\"e5\",\"dim\":2,\"vectors\":[[1,0]]}", MediaType.APPLICATION_JSON));
        // 선언한 dim 과 길이가 다름 (조용한 차원 불일치를 Qdrant 까지 보내지 않는다)
        server.expect(requestTo("http://embedding.test/v1/embed/text"))
                .andRespond(withSuccess("{\"model\":\"e5\",\"dim\":3,\"vectors\":[[1,0]]}", MediaType.APPLICATION_JSON));
        // JSON 이 아님
        server.expect(requestTo("http://embedding.test/v1/embed/text"))
                .andRespond(withSuccess("<html>" + SENTENCE + "</html>", MediaType.TEXT_HTML));

        assertThatThrownBy(() -> client.embedPassages(List.of("a", "b")))
                .hasMessage("embedding embed-text failed: malformed response");
        assertThatThrownBy(() -> client.embedPassages(List.of("a")))
                .hasMessage("embedding embed-text failed: malformed response");
        assertThatThrownBy(() -> client.embedPassages(List.of("a")))
                .isInstanceOf(RagDependencyException.class).hasMessageNotContaining("엄마")
                .hasMessageStartingWith("embedding embed-text failed: ");
    }
}
