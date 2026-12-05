package com.spatialcam.server.metrics;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.ServerSocket;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.client.RestClient;

import com.spatialcam.edge.event.v1.EdgeEventServiceGrpc;
import com.spatialcam.edge.event.v1.EventDTO;
import com.spatialcam.edge.event.v1.EventType;
import com.spatialcam.edge.event.v1.FallData;
import com.spatialcam.server.TestcontainersConfiguration;
import com.spatialcam.server.device.DeviceTestCredentials;

import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;

/**
 * 지표·health 의 노출 범위와 라벨 규칙(MetricsConfig).
 *
 * <p>앱 보안 체인의 마지막 규칙이 permitAll(대시보드 정적 파일)이라, actuator 가 앱 포트에 매핑되면 nginx location / 를 타고 공개된다.
 * 그래서 (a) 앱 포트에는 actuator 가 없고 (b) management 포트에만 있으며 (c) 실제 요청을 흘린 뒤의 지표 본문에 그 요청의
 * id·사용자 이름·검색어가 없다는 것을 실제 Tomcat·Netty·Postgres 로 확인한다. 앱 포트와 gRPC 포트는 서로 다른 고정 포트가 아니라
 * 테스트마다 비어 있는 포트 — management 포트도 RANDOM_PORT 가 0 으로 바꿔 준다(local.management.port).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spatialcam.auth.jwt-secret=dGVzdC1qd3Qtc2VjcmV0LTAxMjM0NTY3ODlhYmNkZWY=",
        // 운영 jar 처럼 정적 대시보드(index.html)가 있는 상태 — 시험 클래스패스에는 dist 가 없으므로 이 시험만 대역을 둔다
        "spring.web.resources.static-locations=classpath:/metrics-static/"
})
@Import(TestcontainersConfiguration.class)
class ManagementExposureTests {

    private static final int GRPC_PORT = freePort();
    static final String PASSWORD = "quiet-metric-harbor";

    @DynamicPropertySource
    static void grpcPort(DynamicPropertyRegistry registry) {
        registry.add("spring.grpc.server.port", () -> GRPC_PORT);
    }

    @Value("${local.server.port}")
    int appPort;

    @Value("${local.management.port}")
    int managementPort;

    @Value("${management.server.address}")
    String managementAddress;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    PasswordEncoder passwordEncoder;

    @Autowired
    org.springframework.context.ApplicationContext context;

    RestClient app;
    RestClient management;
    ManagedChannel channel;

    @BeforeEach
    void setUp() {
        app = client(appPort);
        management = client(managementPort);
        channel = ManagedChannelBuilder.forAddress("127.0.0.1", GRPC_PORT).usePlaintext().build();
    }

    @AfterEach
    void tearDown() throws InterruptedException {
        channel.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
    }

    /** 기본 bind 는 loopback — 운영 compose 만 MANAGEMENT_ADDRESS=0.0.0.0(publish 없음). */
    @Test
    void managementBindsToLoopbackByDefault() {
        assertThat(managementAddress).isEqualTo("127.0.0.1");
        assertThat(managementPort).isNotEqualTo(appPort).isNotEqualTo(GRPC_PORT);
    }

    /**
     * gRPC health 를 앱 health 에 잇는 5초 주기 갱신은 꺼져 있다(유휴 상태의 DB health 확인 없음). gRPC health 서비스 자체는 남는다
     * (DeviceAuthGrpcTests 가 기기 자격 증명을 요구하는 것을 본다).
     */
    @Test
    void theGrpcHealthSchedulerIsOff() throws Exception {
        // 클래스가 public 이 아니라 이름으로 찾는다(이름이 바뀌면 Class.forName 이 실패해 빈 통과가 되지 않는다)
        Class<?> scheduler = Class.forName("org.springframework.boot.grpc.server.autoconfigure.health.GrpcServerHealthScheduler");
        assertThat(context.getBeanNamesForType(scheduler)).isEmpty();
        assertThat(context.getBeansOfType(io.grpc.BindableService.class).values())
                .anyMatch(s -> s.bindService().getServiceDescriptor().getName().equals("grpc.health.v1.Health"));
    }

    /**
     * (a) 앱 포트: actuator 경로는 지표도 health 도 아니다. 정적 대시보드가 있는 상태에서도 그 index.html 로 새지 않고 404
     * (모르는 경로를 index.html 로 돌려주는 SPA fallback 이 없다). 인증된 요청이어도 같다(permitAll 이 아니라 매핑 자체가 없다).
     */
    @Test
    void theAppPortHasNoActuator() {
        ResponseEntity<String> dashboard = get(app, "/", null);
        assertThat(dashboard.getStatusCode().value()).as("static dashboard is served").isEqualTo(200);
        assertThat(dashboard.getBody()).contains("dashboard-stub");

        String token = signUpAndLogIn();
        for (String path : List.of("/actuator", "/actuator/", "/actuator/prometheus", "/actuator/health",
                "/actuator/metrics", "/actuator/env", "/actuator/heapdump", "/prometheus", "/health")) {
            for (String bearer : new String[] {null, token}) {
                ResponseEntity<String> res = get(app, path, bearer);
                assertThat(res.getStatusCode().value()).as("app %s (auth=%s)", path, bearer != null).isEqualTo(404);
                assertThat(String.valueOf(res.getBody())).as(path)
                        .doesNotContain("jvm_", "# TYPE", "\"status\":\"UP\"", "<html");
            }
        }
    }

    /** (b) management 포트: health·prometheus 만. health 는 상태만(구성 요소·상세 없음), 나머지 actuator 는 없다. */
    @Test
    void theManagementPortServesOnlyHealthAndPrometheus() {
        ResponseEntity<String> metrics = get(management, "/actuator/prometheus", null);
        assertThat(metrics.getStatusCode().value()).isEqualTo(200);
        assertThat(metrics.getHeaders().getContentType().toString()).startsWith("text/plain");
        assertThat(metrics.getBody()).contains("jvm_memory_used_bytes", "hikaricp_connections",
                "application=\"spatialcam-server\"");

        ResponseEntity<String> health = get(management, "/actuator/health", null);
        assertThat(health.getStatusCode().value()).isEqualTo(200);
        assertThat(health.getBody()).isEqualTo("{\"status\":\"UP\"}");

        for (String path : List.of("/actuator", "/actuator/metrics", "/actuator/env", "/actuator/beans",
                "/actuator/heapdump", "/actuator/threaddump", "/actuator/loggers", "/actuator/configprops",
                "/actuator/mappings", "/actuator/info", "/actuator/sbom", "/actuator/health/db",
                "/actuator/health/liveness", "/actuator/health/readiness", "/actuator/health/ping",
                "/actuator/prometheus/x", "/health/liveness", "/health/readiness", "/")) {
            assertThat(get(management, path, null).getStatusCode().value()).as("management %s", path).isEqualTo(404);
        }
        // 공개 경로(로그인)도 이 포트에는 없다 — 보안 체인은 permitAll 이지만 매핑이 없다
        assertThat(management.post().uri("/api/auth/login").contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("username", "x", "password", "y")).retrieve().toBodilessEntity().getStatusCode().value())
                .isEqualTo(404);

        // 앱 보안 체인이 management 자식 컨텍스트에도 걸린다(그래서 /actuator/** 는 마지막 규칙 permitAll 로 열린다 — 막는 것은 네트워크).
        // 앱 API 는 이 포트에 없다: 토큰 없이는 체인이 401, 토큰이 있으면 매핑이 없어 404.
        assertThat(get(management, "/api/events", null).getStatusCode().value()).isEqualTo(401);
        assertThat(get(management, "/api/events", signUpAndLogIn()).getStatusCode().value()).isEqualTo(404);
    }

    /**
     * (c) 실제 요청(REST 의 id 경로·검색어 본문·쿼리 문자열·매핑 없는 경로, gRPC 수신)을 흘린 뒤 긁은 본문에 그 값들이 없다.
     * HTTP 지표의 uri 는 템플릿이다.
     */
    @Test
    void scrapedMetricsCarryNoIdsNamesOrQueries() {
        String marker = UUID.randomUUID().toString().replace("-", "").substring(0, 10);
        String camera = "cam-mx" + marker;
        String secret = "c2VjcmV0LWZvci10ZXN0LTEy";
        DeviceTestCredentials.provision(jdbc, passwordEncoder, camera, secret);
        String eventId = camera + "-1762200000000-0";
        String episode = "ep-mx" + marker;
        String query = "qry" + marker;
        String username = "u" + marker;
        String token = signUp(username);

        assertThat(EdgeEventServiceGrpc.newBlockingStub(channel).withInterceptors(DeviceTestCredentials.attach(camera, secret))
                .withDeadlineAfter(10, TimeUnit.SECONDS)
                .sendMetadata(EventDTO.newBuilder().setEventId(eventId).setCameraId(camera)
                        .setType(EventType.EVENT_TYPE_FALL).setTrackId(7).setWallTimeUnixMs(1_762_200_000_000L)
                        .setFall(FallData.newBuilder().setAspectBefore(2.5f).setAspectAfter(0.6f)).build())
                .getAccepted()).isTrue();

        get(app, "/api/events/" + eventId, token);
        get(app, "/api/events/" + eventId + "/hls/index.m3u8", token);
        get(app, "/api/events/" + eventId + "/hls/seg/" + episode + "/0.m4s", token);
        get(app, "/api/events?cameraId=" + camera + "&q=" + query, token);
        get(app, "/api/unknowns/" + eventId + "/frame", token);
        get(app, "/zz-" + marker + "/" + eventId, null);
        app.post().uri("/api/search").header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                .contentType(MediaType.APPLICATION_JSON).body(Map.of("query", query)).retrieve().toEntity(String.class);

        String body = get(management, "/actuator/prometheus", null).getBody();
        assertThat(body).contains("http_server_requests_seconds_count")
                .contains("uri=\"/api/events/{eventId}\"")
                .contains("uri=\"/api/events/{eventId}/hls/index.m3u8\"");
        assertThat(body).doesNotContain(marker, camera, eventId, episode, query, username);
        // 매핑 없는 경로는 템플릿으로 접힌다(실제 경로가 라벨이 되지 않는 1차 방어)
        // (운영처럼 정적 파일이 있으면 정적 처리기의 "/**", 없으면 NOT_FOUND)
        assertThat(body).containsAnyOf("uri=\"NOT_FOUND\"", "uri=\"/**\"");
        // gRPC 관측(Spring gRPC): 시리즈가 실제로 있고, 라벨 키는 이 집합뿐(peer·authority·기기 id 없음) — "없음"만 보면 빈 통과일 수 있다
        List<String> grpc = body.lines().filter(l -> l.startsWith("grpc_server_")).toList();
        assertThat(grpc).anyMatch(l -> l.startsWith("grpc_server_seconds_count{") && l.contains("rpc_method=\"SendMetadata\""));
        assertThat(grpc.stream().flatMap(l -> labelKeys(l).stream()).collect(java.util.stream.Collectors.toSet()))
                .isSubsetOf("application", "error", "grpc_status_code", "rpc_method", "rpc_service", "rpc_type");
        assertThat(body.lines().filter(l -> l.contains("uri=\"")).filter(l -> l.matches(".*uri=\"[^\"{]*[0-9a-f]{10}.*")))
                .as("uri labels are templates, not concrete paths").isEmpty();
    }

    /**
     * 직접 만든 지표가 실제 경로에서 올라가 긁힌다: 이벤트 수신(저장·재전송·거부), 대시보드 SSE 연결 수, 검색 결과 종류(이 시험은
     * rag 꺼짐 → disabled), gRPC 요청 지표(Spring gRPC 관측).
     */
    @Test
    void customMetricsReachTheScrape() throws Exception {
        String camera = "cam-mc" + UUID.randomUUID().toString().replace("-", "").substring(0, 10);
        String secret = "c2VjcmV0LWZvci10ZXN0LTEy";
        DeviceTestCredentials.provision(jdbc, passwordEncoder, camera, secret);
        String before = get(management, "/actuator/prometheus", null).getBody();

        EventDTO event = EventDTO.newBuilder().setEventId(camera + "-1762200000000-0").setCameraId(camera)
                .setType(EventType.EVENT_TYPE_FALL).setTrackId(7).setWallTimeUnixMs(1_762_200_000_000L)
                .setFall(FallData.newBuilder().setAspectBefore(2.5f).setAspectAfter(0.6f)).build();
        var stub = EdgeEventServiceGrpc.newBlockingStub(channel).withInterceptors(DeviceTestCredentials.attach(camera, secret))
                .withDeadlineAfter(10, TimeUnit.SECONDS);
        stub.sendMetadata(event);
        stub.sendMetadata(event);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> stub.sendMetadata(event.toBuilder().setEventId("").build()))
                .isInstanceOf(io.grpc.StatusRuntimeException.class);

        String token = signUpAndLogIn();
        app.post().uri("/api/search").header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                .contentType(MediaType.APPLICATION_JSON).body(Map.of("query", "넘어진 사람")).retrieve().toBodilessEntity();

        java.net.http.HttpClient sse = java.net.http.HttpClient.newHttpClient();
        var opened = sse.sendAsync(java.net.http.HttpRequest.newBuilder(java.net.URI.create("http://127.0.0.1:" + appPort + "/api/stream"))
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + token).build(),
                java.net.http.HttpResponse.BodyHandlers.ofInputStream());
        try {
            assertThat(opened.get(10, TimeUnit.SECONDS).statusCode()).isEqualTo(200);
            String body = get(management, "/actuator/prometheus", null).getBody();

            assertThat(value(body, "spatialcam_stream_connections{application=\"spatialcam-server\"}")).isGreaterThanOrEqualTo(1);
            for (String result : List.of("stored", "duplicate", "rejected")) {
                String series = "spatialcam_ingest_total{application=\"spatialcam-server\",kind=\"event\",result=\"" + result + "\"}";
                assertThat(value(body, series) - value(before, series)).as(result).isEqualTo(1);
            }
            String disabled = "spatialcam_search_seconds_count{application=\"spatialcam-server\",outcome=\"disabled\"}";
            // 검색 요청 하나에 검색 지표 하나(시험 HTTP 클라이언트가 503 을 다시 보낼 수 있어 요청 수와 맞춰 본다)
            String requests = "http_server_requests_seconds_count{application=\"spatialcam-server\",error=\"none\","
                    + "exception=\"none\",method=\"POST\",outcome=\"SERVER_ERROR\",status=\"503\",uri=\"/api/search\"}";
            assertThat(value(body, disabled) - value(before, disabled)).isPositive()
                    .isEqualTo(value(body, requests) - value(before, requests));
            assertThat(body).contains("spatialcam_stream_send_queue", "spatialcam_stream_refused_total",
                    "spatialcam_stream_dropped_total");
        } finally {
            if (opened.isDone() && !opened.isCompletedExceptionally()) {
                opened.get().body().close();   // SSE 연결을 끊는다
            } else {
                opened.cancel(true);
            }
        }
    }

    /** 시리즈 한 줄의 라벨 키들. */
    private static java.util.Set<String> labelKeys(String line) {
        int open = line.indexOf('{');
        int close = line.lastIndexOf('}');
        java.util.Set<String> keys = new java.util.TreeSet<>();
        if (open < 0 || close < open) {
            return keys;
        }
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("([a-zA-Z_][a-zA-Z0-9_]*)=\"").matcher(line.substring(open, close));
        while (m.find()) {
            keys.add(m.group(1));
        }
        return keys;
    }

    /** 긁은 본문에서 그 시리즈(이름과 라벨 그대로)의 값. 없으면 0. */
    private static double value(String body, String series) {
        return body.lines().filter(l -> l.startsWith(series + " ")).findFirst()
                .map(l -> Double.parseDouble(l.substring(series.length() + 1).trim())).orElse(0.0);
    }

    private ResponseEntity<String> get(RestClient client, String path, String bearer) {
        RestClient.RequestHeadersSpec<?> spec = client.get().uri(path);
        if (bearer != null) {
            spec = spec.header(HttpHeaders.AUTHORIZATION, "Bearer " + bearer);
        }
        return spec.retrieve().toEntity(String.class);
    }

    private String signUpAndLogIn() {
        return signUp("u" + UUID.randomUUID().toString().replace("-", "").substring(0, 12));
    }

    private String signUp(String name) {
        assertThat(app.post().uri("/api/auth/signup").contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("username", name, "password", PASSWORD, "privacyConsent", true))
                .retrieve().toBodilessEntity().getStatusCode().value()).isEqualTo(201);
        ResponseEntity<Map> res = app.post().uri("/api/auth/login").contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("username", name, "password", PASSWORD)).retrieve().toEntity(Map.class);
        assertThat(res.getStatusCode().value()).isEqualTo(200);
        return (String) res.getBody().get("access_token");
    }

    private static RestClient client(int port) {
        return RestClient.builder().baseUrl("http://127.0.0.1:" + port)
                .defaultStatusHandler(HttpStatusCode::isError, (req, res) -> { }).build();
    }

    private static int freePort() {
        try (ServerSocket s = new ServerSocket(0)) {
            return s.getLocalPort();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }
}
