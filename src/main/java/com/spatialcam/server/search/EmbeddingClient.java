package com.spatialcam.server.search;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;

import org.springframework.core.io.ByteArrayResource;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.client.MultipartBodyBuilder;
import org.springframework.web.client.RestClient;

/**
 * Python 임베딩 서비스 클라이언트(rag_design 10절). 모델 규칙(e5 의 query/passage 접두어, 전처리)은 서비스 안에 있다 —
 * 서버는 모델을 모르고 kind 만 넘긴다. 모든 벡터는 서비스가 L2 정규화해서 준다.
 *
 * <ul>
 *   <li>경로별 timeout: 질의(질의 벡터·/health)는 짧게, 인덱싱(문장 배치·대표 프레임)은 넉넉히 — RestClient 를 둘 둔다.</li>
 *   <li>{@link #health()} 는 결과를 돌려주기만 한다. 준비 안 됨·차원 불일치로 RAG 를 끌지는 인덱싱 워커가 정한다
 *       (결정 A: 서버 기동은 막지 않는다).</li>
 *   <li>실패는 {@link RagDependencyException} — 메시지에 문장·검색어가 들어가지 않는다(422 는 입력을 되돌려 준다).</li>
 * </ul>
 */
public class EmbeddingClient {

    static final String SERVICE = "embedding";

    /** /health. 모델 로드 중이면 ready=false 이고 dim 은 null. */
    public record Health(boolean ready, String textModel, Integer textDim, String clipModel, Integer clipDim) {
    }

    /** 입력 순서대로의 벡터. */
    public record Vectors(String model, int dim, List<float[]> vectors) {
    }

    /** 대표 프레임 전체 벡터 + 상자마다 crop 벡터(요청한 상자 순서). */
    public record ImageVectors(String model, int dim, float[] frame, List<float[]> crops) {
    }

    private final RestClient queryClient;
    private final RestClient indexClient;

    EmbeddingClient(RestClient queryClient, RestClient indexClient) {
        this.queryClient = queryClient;
        this.indexClient = indexClient;
    }

    public static EmbeddingClient create(RagProperties.Embedding p) {
        return new EmbeddingClient(
                RagHttp.builder(p.url(), p.connectTimeout(), p.queryTimeout()).build(),
                RagHttp.builder(p.url(), p.connectTimeout(), p.indexTimeout()).build());
    }

    public Health health() {
        Map<String, Object> body = RagHttp.call(SERVICE, "health", () -> queryClient.get().uri("/health")
                .retrieve().onStatus(HttpStatusCode::isError, (req, res) -> {
                    throw new RagDependencyException(SERVICE, "health", res.getStatusCode().value(), null);
                })
                .body(RagHttp.JSON_OBJECT));
        if (body == null || !(body.get("ready") instanceof Boolean ready)) {
            throw RagHttp.malformed(SERVICE, "health");
        }
        Map<?, ?> text = body.get("text") instanceof Map<?, ?> m ? m : Map.of();
        Map<?, ?> clip = body.get("clip") instanceof Map<?, ?> m ? m : Map.of();
        return new Health(ready, str(text.get("model")), dim(text.get("dim")), str(clip.get("model")), dim(clip.get("dim")));
    }

    /** 이벤트 문장들 → text 벡터 (kind = passage, 인덱싱 timeout). */
    public Vectors embedPassages(List<String> sentences) {
        return texts(indexClient, "/v1/embed/text", "embed-text", Map.of("texts", sentences, "kind", "passage"),
                sentences.size());
    }

    /** 검색어 → text 질의 벡터 (kind = query, 질의 timeout). */
    public float[] embedQuery(String query) {
        return texts(queryClient, "/v1/embed/text", "embed-text", Map.of("texts", List.of(query), "kind", "query"), 1)
                .vectors().get(0);
    }

    /** 검색어 → CLIP 텍스트 벡터 (frame / person 신호의 질의, 질의 timeout). */
    public float[] embedClipQuery(String query) {
        return texts(queryClient, "/v1/embed/clip-text", "embed-clip-text", Map.of("texts", List.of(query)), 1)
                .vectors().get(0);
    }

    /**
     * 대표 프레임 JPEG (+ 이미지 px 상자들) → CLIP 이미지 벡터 (인덱싱 timeout).
     *
     * @param boxes {x, y, w, h} 이미지 좌표. 비면 frame 만
     */
    public ImageVectors embedImage(byte[] jpeg, List<int[]> boxes) {
        Objects.requireNonNull(jpeg, "jpeg");
        MultipartBodyBuilder form = new MultipartBodyBuilder();
        form.part("image", new ByteArrayResource(jpeg)).filename("keyframe.jpg").contentType(MediaType.IMAGE_JPEG);
        if (!boxes.isEmpty()) {
            form.part("boxes", boxes.stream()
                    .map(b -> "[" + b[0] + "," + b[1] + "," + b[2] + "," + b[3] + "]")
                    .collect(Collectors.joining(",", "[", "]")));
        }
        Map<String, Object> body = RagHttp.call(SERVICE, "embed-image", () -> indexClient.post().uri("/v1/embed/image")
                .contentType(MediaType.MULTIPART_FORM_DATA)
                .body(form.build())
                .retrieve().onStatus(HttpStatusCode::isError, (req, res) -> {
                    throw new RagDependencyException(SERVICE, "embed-image", res.getStatusCode().value(), null);
                })
                .body(RagHttp.JSON_OBJECT));
        if (body == null || !(body.get("dim") instanceof Number dim) || !(body.get("crops") instanceof List<?> crops)
                || crops.size() != boxes.size()) {
            throw RagHttp.malformed(SERVICE, "embed-image");
        }
        float[] frame = checked(RagHttp.floats(body.get("frame"), SERVICE, "embed-image"), dim.intValue(), "embed-image");
        List<float[]> cropVectors = new ArrayList<>();
        for (Object c : crops) {
            cropVectors.add(checked(RagHttp.floats(c, SERVICE, "embed-image"), dim.intValue(), "embed-image"));
        }
        return new ImageVectors(str(body.get("model")), dim.intValue(), frame, List.copyOf(cropVectors));
    }

    private Vectors texts(RestClient client, String path, String operation, Map<String, Object> request, int expected) {
        Map<String, Object> body = RagHttp.call(SERVICE, operation, () -> client.post().uri(path)
                .contentType(MediaType.APPLICATION_JSON)
                .body(request)
                .retrieve().onStatus(HttpStatusCode::isError, (req, res) -> {
                    throw new RagDependencyException(SERVICE, operation, res.getStatusCode().value(), null);
                })
                .body(RagHttp.JSON_OBJECT));
        if (body == null || !(body.get("dim") instanceof Number dim) || !(body.get("vectors") instanceof List<?> list)
                || list.size() != expected) {
            throw RagHttp.malformed(SERVICE, operation);
        }
        List<float[]> vectors = new ArrayList<>(list.size());
        for (Object v : list) {
            vectors.add(checked(RagHttp.floats(v, SERVICE, operation), dim.intValue(), operation));
        }
        return new Vectors(str(body.get("model")), dim.intValue(), List.copyOf(vectors));
    }

    /** 선언한 dim 과 실제 길이가 다르면 해석 실패 — 조용한 차원 불일치를 Qdrant 까지 보내지 않는다. */
    private static float[] checked(float[] v, int dim, String operation) {
        if (v.length != dim || dim <= 0) {
            throw RagHttp.malformed(SERVICE, operation);
        }
        return v;
    }

    private static String str(Object o) {
        return o instanceof String s ? s : null;
    }

    private static Integer dim(Object o) {
        return o instanceof Number n ? n.intValue() : null;
    }
}
