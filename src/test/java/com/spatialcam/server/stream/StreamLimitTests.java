package com.spatialcam.server.stream;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.client.RestClient;

import com.spatialcam.server.TestcontainersConfiguration;

/**
 * 동시 연결 상한과 정리. 상한을 작게(사용자당 2, 전체 3) 둔 별도 컨텍스트에서 돈다 — 다른 테스트가 남긴 연결이
 * 전체 상한 계산에 섞이지 않게. 하트비트를 짧게 해서 끊긴 연결이 빨리 정리되는 것도 본다.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.grpc.server.port=0",
        "spatialcam.auth.jwt-secret=dGVzdC1qd3Qtc2VjcmV0LTAxMjM0NTY3ODlhYmNkZWY=",
        "spatialcam.stream.max-per-user=2",
        "spatialcam.stream.max-total=3",
        "spatialcam.stream.heartbeat-ms=200"
})
@Import(TestcontainersConfiguration.class)
class StreamLimitTests {

    static final String PASSWORD = "quiet-limit-river";

    @Value("${local.server.port}")
    int port;

    @Autowired
    StreamRegistry registry;

    @Test
    void limitsAreEnforcedAndClosedStreamsFreeTheirSlot() throws Exception {
        RestClient http = RestClient.builder().baseUrl("http://localhost:" + port)
                .defaultStatusHandler(HttpStatusCode::isError, (req, res) -> { }).build();
        String alice = token(http);
        String bob = token(http);

        SseTestClient a1 = SseTestClient.open(port, alice);
        SseTestClient a2 = SseTestClient.open(port, alice);
        try (SseTestClient a3 = SseTestClient.open(port, alice)) {
            assertThat(a1.status).isEqualTo(200);
            assertThat(a2.status).isEqualTo(200);
            assertThat(a3.status).isEqualTo(429);                                     // 사용자당 상한
            assertThat(a3.response.headers().firstValue("Retry-After")).hasValue("10");
        }

        SseTestClient b1 = SseTestClient.open(port, bob);
        try (SseTestClient b2 = SseTestClient.open(port, bob)) {
            assertThat(b1.status).isEqualTo(200);
            assertThat(b2.status).isEqualTo(429);                                     // 전체 상한 (2 + 1 = 3)
        }

        // 브라우저 탭을 닫은 것처럼 말없이 끊는다 → 다음 하트비트 전송이 실패하며 정리돼야 한다
        a1.close();
        long deadline = System.currentTimeMillis() + 5_000;
        while (registry.openCount() > 2 && System.currentTimeMillis() < deadline) {
            Thread.sleep(50);
        }
        assertThat(registry.openCount()).isEqualTo(2);

        try (SseTestClient b2 = SseTestClient.open(port, bob)) {
            assertThat(b2.status).isEqualTo(200);                                     // 빈 자리를 쓴다
        } finally {
            a2.close();
            b1.close();
        }
    }

    private String token(RestClient http) {
        String name = "u" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        assertThat(http.post().uri("/api/auth/signup").contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("username", name, "password", PASSWORD, "privacyConsent", true))
                .retrieve().toBodilessEntity().getStatusCode().value()).isEqualTo(201);
        ResponseEntity<Map> login = http.post().uri("/api/auth/login").contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("username", name, "password", PASSWORD)).retrieve().toEntity(Map.class);
        return (String) login.getBody().get("access_token");
    }
}
