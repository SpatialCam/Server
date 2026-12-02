package com.spatialcam.server.search;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.client.RestClient;

import com.spatialcam.server.TestcontainersConfiguration;

/**
 * 기본 설정(rag.enabled=false, eval-mode=false)에서의 /api/search — 컨트롤러는 그대로 있고 503 search-disabled(결정 B).
 * EventFeedTests 와 같은 설정이라 Spring 테스트 컨텍스트를 같이 쓴다.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.grpc.server.port=0",
        "spatialcam.auth.admin-password=feed-test-admin",
        "spatialcam.auth.jwt-secret=dGVzdC1qd3Qtc2VjcmV0LTAxMjM0NTY3ODlhYmNkZWY="
})
@Import(TestcontainersConfiguration.class)
class SearchDisabledTests {

    @Value("${local.server.port}")
    int port;

    @Test
    void disabledRagAnswers503SearchDisabled() {
        RestClient http = client();
        String token = login(http);

        ResponseEntity<Map> res = post(http, token, Map.of("query", "어제 넘어진 사람"));

        assertThat(res.getStatusCode().value()).isEqualTo(503);
        assertThat(res.getBody()).containsEntry("type", SearchController.DISABLED_TYPE.toString())
                .containsEntry("status", 503);
        assertThat((String) res.getBody().get("detail")).doesNotContain("넘어진");
    }

    @Test
    void referenceTimeOutsideEvaluationModeIs400() {
        RestClient http = client();
        ResponseEntity<Map> res = post(http, login(http),
                Map.of("query", "어제", "referenceTime", "2026-11-25T21:00:00+09:00"));

        assertThat(res.getStatusCode().value()).isEqualTo(400);
        assertThat((String) res.getBody().get("detail")).contains("evaluation mode");
    }

    /** 절제 선택(6-4 S1)도 평가 전용 — 운영(eval-mode=false)에서는 값이 맞아도 400. */
    @Test
    void ablationOutsideEvaluationModeIs400() {
        RestClient http = client();
        ResponseEntity<Map> res = post(http, login(http),
                Map.of("query", "넘어진 사람", "ablation", Map.of("signals", List.of("text"))));

        assertThat(res.getStatusCode().value()).isEqualTo(400);
        assertThat((String) res.getBody().get("detail")).contains("evaluation mode").doesNotContain("넘어진");
    }

    @Test
    void anonymousIs401EvenWhenDisabled() {
        int status = client().post().uri("/api/search").contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("query", "x")).retrieve().toBodilessEntity().getStatusCode().value();
        assertThat(status).isEqualTo(401);
        assertThat(client().get().uri("/api/search/status").retrieve().toBodilessEntity().getStatusCode().value())
                .isEqualTo(401);
    }

    @Test
    void statusSaysDisabledSoTheDashboardCanHideSearch() {
        RestClient http = client();
        ResponseEntity<Map> res = http.get().uri("/api/search/status")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + login(http)).retrieve().toEntity(Map.class);

        assertThat(res.getStatusCode().value()).isEqualTo(200);   // 꺼짐은 상태 조회의 오류가 아니다 — 503 은 POST 만
        assertThat(res.getBody()).containsExactlyEntriesOf(Map.of("enabled", false));
    }

    private RestClient client() {
        return RestClient.builder().baseUrl("http://localhost:" + port)
                .defaultStatusHandler(HttpStatusCode::isError, (req, res) -> { }).build();
    }

    private static ResponseEntity<Map> post(RestClient http, String token, Map<String, Object> body) {
        return http.post().uri("/api/search").header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                .contentType(MediaType.APPLICATION_JSON).body(body).retrieve().toEntity(Map.class);
    }

    private static String login(RestClient http) {
        String name = "u" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        http.post().uri("/api/auth/signup").contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("username", name, "password", "quiet-search-river", "privacyConsent", true))
                .retrieve().toBodilessEntity();
        return (String) http.post().uri("/api/auth/login").contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("username", name, "password", "quiet-search-river")).retrieve().toEntity(Map.class)
                .getBody().get("access_token");
    }
}
