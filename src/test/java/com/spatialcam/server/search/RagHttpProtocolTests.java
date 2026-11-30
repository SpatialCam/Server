package com.spatialcam.server.search;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

/**
 * 실제 소켓 위에서 두 클라이언트가 무엇을 보내는지 — MockRestServiceServer 는 HTTP 를 거치지 않아 못 잡는 것.
 *
 * <p>회귀: JDK HttpClient 기본(HTTP/2)은 평문 요청에 {@code Upgrade: h2c} 를 붙이고, 임베딩 서비스(uvicorn)는 그 요청의
 * 본문을 버려 422 를 냈다(실서버에서 인덱싱 0건). 여기서는 업그레이드 헤더가 없고 본문이 그대로 도착하는지를 고정한다.
 */
class RagHttpProtocolTests {

    record Received(String method, String path, String upgrade, String http2Settings, String body) {
    }

    private HttpServer server;
    private final List<Received> received = new CopyOnWriteArrayList<>();
    private volatile String responseBody = "{}";

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", this::handle);
        server.start();
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    private void handle(HttpExchange ex) throws IOException {
        String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        received.add(new Received(ex.getRequestMethod(), ex.getRequestURI().getPath(),
                ex.getRequestHeaders().getFirst("Upgrade"), ex.getRequestHeaders().getFirst("HTTP2-Settings"), body));
        byte[] out = responseBody.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().add("Content-Type", "application/json");
        ex.sendResponseHeaders(200, out.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(out);
        }
    }

    private URI url() {
        return URI.create("http://127.0.0.1:" + server.getAddress().getPort());
    }

    @Test
    void embeddingRequestsAreHttp11WithTheBodyIntact() {
        responseBody = "{\"model\":\"m\",\"dim\":2,\"vectors\":[[0.6,0.8]]}";
        EmbeddingClient client = EmbeddingClient.create(new RagProperties.Embedding(url(), Duration.ofSeconds(2),
                Duration.ofSeconds(2), Duration.ofSeconds(2)));

        assertThat(client.embedPassages(List.of("사람이 넘어졌다.")).vectors()).hasSize(1);

        Received r = received.get(0);
        assertThat(r.method()).isEqualTo("POST");
        assertThat(r.path()).isEqualTo("/v1/embed/text");
        assertThat(r.upgrade()).as("no h2c upgrade").isNull();
        assertThat(r.http2Settings()).isNull();
        assertThat(r.body()).contains("\"texts\"", "사람이 넘어졌다.", "\"passage\"");
    }

    @Test
    void qdrantRequestsAreHttp11WithTheBodyIntact() {
        responseBody = "{\"result\":{\"count\":0},\"status\":\"ok\"}";
        QdrantClient client = QdrantClient.create(new RagProperties.Qdrant(url(), "k", "events", Duration.ofSeconds(2),
                Duration.ofSeconds(2)));

        assertThat(client.count(QdrantClient.SearchFilter.cameras(Set.of("cam-1")))).isZero();

        Received r = received.get(0);
        assertThat(r.path()).isEqualTo("/collections/events/points/count");
        assertThat(r.upgrade()).as("no h2c upgrade").isNull();
        assertThat(r.http2Settings()).isNull();
        assertThat(r.body()).contains("\"camera_id\"", "cam-1");
    }
}
