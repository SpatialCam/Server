package com.spatialcam.server.device;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.net.ServerSocket;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Bean;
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

import com.google.protobuf.ByteString;
import com.spatialcam.edge.event.v1.Ack;
import com.spatialcam.edge.event.v1.ClipChunk;
import com.spatialcam.edge.event.v1.ClipHeader;
import com.spatialcam.edge.event.v1.EdgeEventServiceGrpc;
import com.spatialcam.edge.event.v1.EventDTO;
import com.spatialcam.edge.event.v1.EventType;
import com.spatialcam.edge.event.v1.FallData;
import com.spatialcam.edge.event.v1.ProfileChangesRequest;
import com.spatialcam.edge.event.v1.ProfileChangesResponse;
import com.spatialcam.edge.event.v1.ProfileSyncServiceGrpc;
import com.spatialcam.server.TestcontainersConfiguration;
import com.spatialcam.server.auth.AuthCookies;

import io.grpc.BindableService;
import io.grpc.ClientInterceptor;
import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import io.grpc.Metadata;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.health.v1.HealthCheckRequest;
import io.grpc.health.v1.HealthGrpc;
import io.grpc.stub.MetadataUtils;
import io.grpc.stub.StreamObserver;

/**
 * 엣지 기기 인증의 실제 조립: Spring 이 건 전역 interceptor + 실제 Postgres(cameras) + 실제 Netty(평문, 엣지 GRPC_TLS=0 과 같은
 * 경로) + 실제 Tomcat(REST). 사용자 요구 "기기 경로와 사람 경로를 섞지 않는다" 를 교차 테스트로 고정한다.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spatialcam.auth.jwt-secret=dGVzdC1qd3Qtc2VjcmV0LTAxMjM0NTY3ODlhYmNkZWY="
})
@Import(TestcontainersConfiguration.class)
class DeviceAuthGrpcTests {

    private static final int GRPC_PORT = freePort();
    static final String PASSWORD = "quiet-lake-morning";

    @DynamicPropertySource
    static void grpcPort(DynamicPropertyRegistry registry) {
        registry.add("spring.grpc.server.port", () -> GRPC_PORT);
    }

    /**
     * ProfileSyncService 는 아직 서버에 없다(후속). 테스트에서만 하나 등록해, 새 서비스가 따로 설정하지 않아도 같은 기기
     * 인증을 타는지(deny by default) 고정한다.
     */
    @TestConfiguration(proxyBeanMethods = false)
    static class FutureService {

        @Bean
        BindableService testProfileSync() {
            return new ProfileSyncServiceGrpc.ProfileSyncServiceImplBase() {
                @Override
                public void getProfileChanges(ProfileChangesRequest request,
                                              StreamObserver<ProfileChangesResponse> response) {
                    response.onNext(ProfileChangesResponse.newBuilder().setVersion(request.getSinceVersion()).build());
                    response.onCompleted();
                }
            };
        }
    }

    @Value("${local.server.port}")
    int httpPort;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    PasswordEncoder passwordEncoder;

    @Autowired
    ApplicationContext context;

    ManagedChannel channel;
    RestClient http;
    String camera;
    String secret;

    @BeforeEach
    void setUp() {
        camera = "cam-" + UUID.randomUUID();
        secret = "c2VjcmV0LWZvci10ZXN0LTEy";
        DeviceTestCredentials.provision(jdbc, passwordEncoder, camera, secret);   // 출고만 — 주인 없음(claim 전)
        channel = ManagedChannelBuilder.forAddress("127.0.0.1", GRPC_PORT).usePlaintext().build();
        http = RestClient.builder().baseUrl("http://localhost:" + httpPort)
                .defaultStatusHandler(HttpStatusCode::isError, (req, res) -> { }).build();
    }

    @AfterEach
    void tearDown() throws InterruptedException {
        channel.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
    }

    // ---------------------------------------------------------------- 기기 인증

    /** 사용자 결정 D: claim 전(owner_id null) 카메라도 인증되면 수신한다 — 주인이 없으니 아무에게도 보이지 않는다. */
    @Test
    void provisionedButUnclaimedCameraIsAccepted() {
        String id = "e-" + UUID.randomUUID();

        assertThat(send(attach(camera, secret), event(id, camera)).getAccepted()).isTrue();

        assertThat(eventCount(id)).isEqualTo(1);
        assertThat(jdbc.sql("select owner_id is null from cameras where camera_id = :c").param("c", camera)
                .query(Boolean.class).single()).isTrue();
    }

    @Test
    void everyCredentialProblemIsTheSameUnauthenticatedAndStoresNothing() {
        String id = "e-" + UUID.randomUUID();

        for (ClientInterceptor creds : List.of(
                attach(camera, "d3JvbmctZGV2aWNlLXNlY3Jl"),          // 틀린 비밀번호
                attach("cam-" + UUID.randomUUID(), secret),            // 출고되지 않은 camera_id
                attach(null, null),                                    // 없음
                attach(camera, null),
                attach("not a camera id", secret))) {                  // 형식 오류
            assertUnauthenticated(() -> send(creds, event(id, camera)));
        }
        assertThat(eventCount(id)).isZero();
    }

    /** 클립은 본문을 받기 전에 거부 — 행·오브젝트가 생기지 않는다. */
    @Test
    void clipWithBadCredentialsIsRejectedAndNothingIsStored() throws Exception {
        String id = "e-" + UUID.randomUUID();
        CountDownLatch done = new CountDownLatch(1);
        AtomicReference<Throwable> error = new AtomicReference<>();
        StreamObserver<ClipChunk> requests = EdgeEventServiceGrpc.newStub(channel)
                .withInterceptors(attach(camera, "d3JvbmctZGV2aWNlLXNlY3Jl"))
                .withDeadlineAfter(10, TimeUnit.SECONDS)
                .streamVideoClip(new StreamObserver<>() {
                    @Override
                    public void onNext(Ack value) {
                    }

                    @Override
                    public void onError(Throwable t) {
                        error.set(t);
                        done.countDown();
                    }

                    @Override
                    public void onCompleted() {
                        done.countDown();
                    }
                });
        requests.onNext(ClipChunk.newBuilder().setHeader(ClipHeader.newBuilder().setEventId(id).setCameraId(camera)
                .setTotalBytes(4).setContentType("video/mp4")).build());
        requests.onNext(ClipChunk.newBuilder().setData(ByteString.copyFromUtf8("abcd")).build());
        requests.onCompleted();

        assertThat(done.await(10, TimeUnit.SECONDS)).isTrue();
        assertThat(Status.fromThrowable(error.get()).getCode()).isEqualTo(Status.Code.UNAUTHENTICATED);
        assertThat(jdbc.sql("select count(*) from clips where event_id = :id").param("id", id)
                .query(Integer.class).single()).isZero();
    }

    /** 새 서비스도 설정 없이 같은 인증을 탄다(ProfileSyncService 대비, 결정: 면제 목록 없음). */
    @Test
    void servicesAddedLaterAreProtectedWithoutExtraConfiguration() {
        ProfileChangesRequest req = ProfileChangesRequest.newBuilder().setCameraId(camera).setSinceVersion(7).build();

        assertUnauthenticated(() -> ProfileSyncServiceGrpc.newBlockingStub(channel)
                .withDeadlineAfter(10, TimeUnit.SECONDS).getProfileChanges(req));
        assertThat(ProfileSyncServiceGrpc.newBlockingStub(channel).withInterceptors(attach(camera, secret))
                .withDeadlineAfter(10, TimeUnit.SECONDS).getProfileChanges(req).getVersion()).isEqualTo(7);
    }

    /** 면제 목록 없음 — Spring 이 자동으로 거는 health 서비스도 기기 자격 증명이 있어야 한다. */
    @Test
    void healthServiceRequiresDeviceCredentialsToo() {
        HealthCheckRequest req = HealthCheckRequest.getDefaultInstance();

        assertUnauthenticated(() -> HealthGrpc.newBlockingStub(channel).withDeadlineAfter(10, TimeUnit.SECONDS).check(req));
        assertThat(HealthGrpc.newBlockingStub(channel).withInterceptors(attach(camera, secret))
                .withDeadlineAfter(10, TimeUnit.SECONDS).check(req).getStatus()).isNotNull();
    }

    /** 사용자 결정 A: reflection(서비스 목록 노출)은 등록되지 않는다. */
    @Test
    void reflectionIsNotRegistered() {
        List<String> services = context.getBeansOfType(BindableService.class).values().stream()
                .map(s -> s.bindService().getServiceDescriptor().getName()).toList();

        assertThat(services).contains(EdgeEventServiceGrpc.SERVICE_NAME)
                .noneMatch(name -> name.startsWith("grpc.reflection"));
    }

    // ---------------------------------------------------------------- 연결 상태 (last_seen_at)

    /** 인증에 성공하면 last_seen_at 이 기록되고, 주인은 GET /api/cameras 의 lastSeenAt 으로 본다. 간격 안의 호출은 다시 쓰지 않는다. */
    @Test
    void lastSeenIsRecordedOnAuthenticationAndShownToTheOwner() {
        String jwt = signUpAndLogIn();
        assertThat(http.post().uri("/api/cameras").contentType(MediaType.APPLICATION_JSON)
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + jwt)
                .body(Map.of("cameraId", camera, "deviceSecret", secret))
                .retrieve().toBodilessEntity().getStatusCode().value()).isEqualTo(201);
        assertThat(myCamera(jwt)).containsEntry("lastSeenAt", null);                 // 아직 한 번도 안 옴

        send(attach(camera, secret), event("e-" + UUID.randomUUID(), camera));
        Object first = myCamera(jwt).get("lastSeenAt");
        assertThat(first).isNotNull();

        send(attach(camera, secret), event("e-" + UUID.randomUUID(), camera));     // 간격(60 s) 안 — 다시 쓰지 않는다
        assertThat(myCamera(jwt).get("lastSeenAt")).isEqualTo(first);

        assertUnauthenticated(() -> send(attach(camera, "d3JvbmctZGV2aWNlLXNlY3Jl"), event("e-x", camera)));
        assertThat(myCamera(jwt).get("lastSeenAt")).isEqualTo(first);              // 실패는 연결로 치지 않는다
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> myCamera(String jwt) {
        ResponseEntity<List> res = http.get().uri("/api/cameras").header(HttpHeaders.AUTHORIZATION, "Bearer " + jwt)
                .retrieve().toEntity(List.class);
        assertThat(res.getStatusCode().value()).isEqualTo(200);
        return ((List<Map<String, Object>>) res.getBody()).stream().filter(m -> camera.equals(m.get("cameraId")))
                .findFirst().orElseThrow();
    }

    // ---------------------------------------------------------------- 사람 경로와 분리 (교차)

    /** (a) 기기 자격 증명은 REST 에서 아무 효력이 없다 — 기기 비밀번호로 사용자 API 를 쓸 수 없다. */
    @Test
    void deviceCredentialsDoNotAuthenticateRestRequests() {
        for (String path : List.of("/api/cameras", "/api/events", "/api/unknowns")) {
            ResponseEntity<Void> res = http.get().uri(path)
                    .header("x-camera-id", camera).header("x-device-secret", secret)
                    .retrieve().toBodilessEntity();
            assertThat(res.getStatusCode().value()).as(path).isEqualTo(401);
        }
    }

    /**
     * 경로 혼선: REST 포트(8080)에 gRPC 경로로 보낸 요청은 gRPC 서비스에 닿지 않는다(gRPC 는 Netty 50051 에만 있다).
     * 유효한 기기 자격 증명을 실어도 마찬가지 — 저장되지 않는다.
     */
    @Test
    void grpcPathOnTheRestPortNeverReachesTheService() {
        String id = "e-" + UUID.randomUUID();
        byte[] message = event(id, camera).toByteArray();
        byte[] framed = new byte[5 + message.length];                 // gRPC 프레임: 압축 플래그 1 + 길이 4 + 본문
        java.nio.ByteBuffer.wrap(framed).put((byte) 0).putInt(message.length).put(message);

        ResponseEntity<byte[]> res = http.post().uri("/" + EdgeEventServiceGrpc.getSendMetadataMethod().getFullMethodName())
                .contentType(MediaType.parseMediaType("application/grpc"))
                .header("x-camera-id", camera).header("x-device-secret", secret)
                .body(framed).retrieve().toEntity(byte[].class);

        assertThat(res.getStatusCode().is2xxSuccessful()).as("status %s", res.getStatusCode()).isFalse();
        assertThat(eventCount(id)).isZero();
    }

    /** (b) 유효한 사용자 JWT(헤더·쿠키)는 gRPC 에서 아무 효력이 없다 — 기기 자격 증명만 통한다. */
    @Test
    void userJwtDoesNotAuthenticateGrpcCalls() {
        String jwt = signUpAndLogIn();
        assertThat(http.get().uri("/api/cameras").header(HttpHeaders.AUTHORIZATION, "Bearer " + jwt)
                .retrieve().toBodilessEntity().getStatusCode().value()).isEqualTo(200);   // REST 에서는 유효한 토큰

        Metadata human = new Metadata();
        human.put(Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER), "Bearer " + jwt);
        human.put(Metadata.Key.of("cookie", Metadata.ASCII_STRING_MARSHALLER), AuthCookies.NAME + "=" + jwt);

        assertUnauthenticated(() -> send(MetadataUtils.newAttachHeadersInterceptor(human),
                event("e-" + UUID.randomUUID(), camera)));
    }

    // ---------------------------------------------------------------- helpers

    private Ack send(ClientInterceptor creds, EventDTO event) {
        return EdgeEventServiceGrpc.newBlockingStub(channel).withInterceptors(creds)
                .withDeadlineAfter(10, TimeUnit.SECONDS).sendMetadata(event);
    }

    private static ClientInterceptor attach(String cameraId, String secret) {
        return DeviceTestCredentials.attach(cameraId, secret);
    }

    private static void assertUnauthenticated(Runnable call) {
        assertThatThrownBy(call::run).isInstanceOfSatisfying(StatusRuntimeException.class, e -> {
            assertThat(e.getStatus().getCode()).isEqualTo(Status.Code.UNAUTHENTICATED);
            assertThat(e.getStatus().getDescription()).isEqualTo(DeviceAuthInterceptor.UNAUTHENTICATED_DETAIL);
        });
    }

    private static EventDTO event(String eventId, String cameraId) {
        return EventDTO.newBuilder().setEventId(eventId).setCameraId(cameraId).setType(EventType.EVENT_TYPE_FALL)
                .setTrackId(7).setWallTimeUnixMs(1_762_200_000_000L)
                .setFall(FallData.newBuilder().setAspectBefore(2.5f).setAspectAfter(0.6f)).build();
    }

    private int eventCount(String eventId) {
        return jdbc.sql("select count(*) from events where event_id = :id").param("id", eventId)
                .query(Integer.class).single();
    }

    private String signUpAndLogIn() {
        String name = "u" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        assertThat(http.post().uri("/api/auth/signup").contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("username", name, "password", PASSWORD, "privacyConsent", true))
                .retrieve().toBodilessEntity().getStatusCode().value()).isEqualTo(201);
        ResponseEntity<Map> res = http.post().uri("/api/auth/login").contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("username", name, "password", PASSWORD)).retrieve().toEntity(Map.class);
        assertThat(res.getStatusCode().value()).isEqualTo(200);
        return (String) res.getBody().get("access_token");
    }

    private static int freePort() {
        try (ServerSocket s = new ServerSocket(0)) {
            return s.getLocalPort();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }
}
