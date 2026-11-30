package com.spatialcam.server.search;

import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

/**
 * 임베딩·Qdrant 클라이언트가 같이 쓰는 HTTP 규칙: timeout 을 명시한 RestClient, 그리고 실패를
 * {@link RagDependencyException}(상태 코드·작업 이름만)으로 바꾸는 감싸기.
 */
final class RagHttp {

    static final ParameterizedTypeReference<Map<String, Object>> JSON_OBJECT = new ParameterizedTypeReference<>() {
    };

    private RagHttp() {
    }

    /**
     * connect / read timeout 을 둘 다 건 RestClient 빌더. 기본 timeout(무한 대기)을 쓰지 않는다.
     *
     * <p><b>HTTP/1.1 고정</b>: JDK HttpClient 의 기본은 HTTP/2 라 평문 http:// 요청마다 {@code Upgrade: h2c} 를 붙인다. 임베딩
     * 서비스(uvicorn)는 h2c 를 지원하지 않아 업그레이드 요청의 본문을 버리고 FastAPI 가 422(body Field required)를 낸다 —
     * 실서버 연결에서 인덱싱이 전부 막혔던 원인. 두 의존 서비스 모두 compose 내부망·평문이라 HTTP/2 로 얻는 것이 없다.
     */
    static RestClient.Builder builder(URI baseUrl, Duration connectTimeout, Duration readTimeout) {
        HttpClient http = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(connectTimeout)
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
        JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(http);
        factory.setReadTimeout(readTimeout);
        return RestClient.builder().baseUrl(baseUrl.toString()).requestFactory(factory);
    }

    /**
     * 호출을 감싼다. HTTP 오류 응답은 각 클라이언트의 onStatus 가 {@link RagDependencyException} 으로 바꿔 던지고,
     * 여기서는 그 밖의 클라이언트 예외(연결 실패·timeout·응답 해석 실패)를 예외 클래스명만 담아 바꾼다 — 원인 예외의
     * 메시지에는 응답 본문이 들어갈 수 있어 붙이지 않는다.
     */
    static <T> T call(String service, String operation, Supplier<T> call) {
        try {
            return call.get();
        } catch (RagDependencyException e) {
            throw e;
        } catch (ResourceAccessException e) {
            // 연결 실패·timeout — 응답을 못 받았다
            throw new RagDependencyException(service, operation, RagDependencyException.Reason.IO, rootName(e));
        } catch (RestClientException | IllegalStateException | ClassCastException e) {
            // 응답은 왔는데 읽을 수 없다(알 수 없는 content type, JSON 파싱 실패 등)
            throw new RagDependencyException(service, operation, RagDependencyException.Reason.MALFORMED, rootName(e));
        }
    }

    /** 응답이 기대한 모양이 아닐 때. */
    static RagDependencyException malformed(String service, String operation) {
        return new RagDependencyException(service, operation, RagDependencyException.Reason.MALFORMED,
                "malformed response");
    }

    static float[] floats(Object value, String service, String operation) {
        if (!(value instanceof List<?> list)) {
            throw malformed(service, operation);
        }
        float[] out = new float[list.size()];
        for (int i = 0; i < out.length; i++) {
            if (!(list.get(i) instanceof Number n) || !Float.isFinite(n.floatValue())) {
                throw malformed(service, operation);
            }
            out[i] = n.floatValue();
        }
        return out;
    }

    private static String rootName(Throwable e) {
        Throwable t = e;
        while (t.getCause() != null && t.getCause() != t) {
            t = t.getCause();
        }
        return t == e ? e.getClass().getSimpleName() : e.getClass().getSimpleName() + "/" + t.getClass().getSimpleName();
    }
}
