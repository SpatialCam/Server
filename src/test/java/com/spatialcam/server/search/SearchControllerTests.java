package com.spatialcam.server.search;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.core.Authentication;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;

import com.spatialcam.server.auth.TokenService;

import tools.jackson.databind.json.JsonMapper;

/**
 * 컨트롤러의 평가 모드 분기(6-4 S3 reviewer 후속): 서비스가 평가 정보(topCosines·signals)를 돌려줘도 평가 모드가 아니면 응답에 debug
 * 키 자체가 없다. 통합 테스트(SearchApiTests)는 평가 모드로 뜨므로 운영 쪽 분기는 여기서 서비스를 mock 해 확인한다.
 */
class SearchControllerTests {

    private static final String QUERY = "넘어진 사람";

    private final SearchService service = mock(SearchService.class);
    private final SearchController controller = new SearchController(service);
    private final JsonMapper json = JsonMapper.builder().build();
    private final Authentication alice = new JwtAuthenticationToken(
            Jwt.withTokenValue("t").header("alg", "none").claim(TokenService.UID_CLAIM, 7L).build());

    @BeforeEach
    void stub() {
        when(service.search(eq(7L), eq(QUERY), isNull(), isNull())).thenReturn(new SearchService.Result(
                new ParsedQuery(null, null, null, QUERY, List.of()), true, List.of(), Interpretation.Source.RULE,
                Map.of("text", 0.42), List.of("text", "frame", "person")));
    }

    @Test
    void productionResponsesHaveNoDebugKey() {
        when(service.evalMode()).thenReturn(false);

        SearchController.SearchResponse res = controller.search(alice, new SearchController.SearchRequest(QUERY, null, null));

        assertThat(res.debug()).isNull();
        assertThat(json.writeValueAsString(res)).doesNotContain("debug").doesNotContain("0.42").doesNotContain("signals");
    }

    @Test
    void evaluationResponsesCarryTheDebugBlock() {
        when(service.evalMode()).thenReturn(true);

        SearchController.SearchResponse res = controller.search(alice, new SearchController.SearchRequest(QUERY, null, null));

        assertThat(json.writeValueAsString(res))
                .contains("\"debug\":{\"topCosines\":{\"text\":0.42},\"signals\":[\"text\",\"frame\",\"person\"]}");
    }
}
