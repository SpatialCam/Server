package com.spatialcam.server.device;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiFunction;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.security.crypto.password.PasswordEncoder;

import com.google.protobuf.ByteString;
import com.spatialcam.edge.event.v1.Ack;
import com.spatialcam.edge.event.v1.ClipChunk;
import com.spatialcam.edge.event.v1.ClipHeader;
import com.spatialcam.edge.event.v1.EdgeEventServiceGrpc;
import com.spatialcam.edge.event.v1.EventDTO;
import com.spatialcam.server.device.DeviceAuthenticator.Outcome;
import com.spatialcam.server.device.DeviceContext.AuthenticatedDevice;

import io.grpc.ClientInterceptor;
import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import io.grpc.Metadata;
import io.grpc.Server;
import io.grpc.ServerBuilder;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import io.grpc.ServerInterceptors;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.stub.MetadataUtils;
import io.grpc.stub.StreamObserver;

/**
 * 기기 인증 interceptor 의 상태 코드 계약(엣지가 이것으로 분기)과 경계: 실제 Netty 서버(loopback, 포트 0) + 결과를 정해 둔
 * 검증기. 검증기 자체(bcrypt·캐시)는 DeviceAuthenticatorTests, 실제 DB·Spring 조립은 DeviceAuthGrpcTests.
 */
@ExtendWith(OutputCaptureExtension.class)
class DeviceAuthInterceptorTests {

    static final String CAMERA = "cam-int-1";
    static final String SECRET = "aW50ZXJjZXB0b3ItdGVzdA00";

    final List<String> seen = new CopyOnWriteArrayList<>();      // 서비스가 본 기기 (DeviceContext)
    final AtomicInteger chunks = new AtomicInteger();            // 서비스가 받은 클립 메시지 수
    final AtomicInteger checks = new AtomicInteger();            // 검증기 호출 수
    final List<String> innerHeaders = new CopyOnWriteArrayList<>();   // 안쪽 interceptor 가 본 metadata 키
    volatile BiFunction<String, String, Outcome> verdict = (id, secret) -> Outcome.AUTHENTICATED;

    Server server;
    ManagedChannel channel;

    @AfterEach
    void stop() throws InterruptedException {
        if (channel != null) {
            channel.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
        }
        if (server != null) {
            server.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
        }
    }

    @Test
    void authenticatedDeviceReachesTheServiceThroughTheGrpcContext() throws Exception {
        start(true);

        assertThat(send(attach(CAMERA, SECRET)).getAccepted()).isTrue();

        assertThat(seen).containsExactly(CAMERA);
        assertThat(DeviceContext.current()).isEmpty();               // 이 (테스트) 스레드에는 없다 — call 의 Context 에만
    }

    @Test
    void rejectedCredentialsAreUnauthenticatedWithAFixedDetailAndNeverReachTheService() throws Exception {
        verdict = (id, secret) -> Outcome.REJECTED;
        start(true);

        for (ClientInterceptor creds : List.of(attach(CAMERA, "wrong"), attach(null, null), attach(CAMERA, null))) {
            assertStatus(() -> send(creds), Status.Code.UNAUTHENTICATED, DeviceAuthInterceptor.UNAUTHENTICATED_DETAIL);
        }
        assertThat(seen).isEmpty();
    }

    /** 사람 경로와 분리: 사용자 JWT(authorization·쿠키)는 gRPC 에서 아무 효력이 없다 — 기기 헤더만 본다. */
    @Test
    void humanCredentialsAreIgnoredOnGrpc() throws Exception {
        AtomicReference<String> sawId = new AtomicReference<>("unset");
        verdict = (id, secret) -> {
            sawId.set(id);
            return id == null ? Outcome.REJECTED : Outcome.AUTHENTICATED;
        };
        start(true);
        Metadata human = new Metadata();
        human.put(Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER), "Bearer eyJhbGciOiJIUzI1NiJ9.e30.x");
        human.put(Metadata.Key.of("cookie", Metadata.ASCII_STRING_MARSHALLER), "spatialcam_token=eyJhbGciOiJIUzI1NiJ9.e30.x");

        assertStatus(() -> send(MetadataUtils.newAttachHeadersInterceptor(human)), Status.Code.UNAUTHENTICATED,
                DeviceAuthInterceptor.UNAUTHENTICATED_DETAIL);
        assertThat(sawId.get()).isNull();
    }

    @Test
    void overloadIsResourceExhausted() throws Exception {
        verdict = (id, secret) -> Outcome.OVERLOADED;
        start(true);

        assertStatus(() -> send(attach(CAMERA, SECRET)), Status.Code.RESOURCE_EXHAUSTED,
                DeviceAuthInterceptor.OVERLOADED_DETAIL);
    }

    /** DB 를 못 읽으면 UNAVAILABLE — UNKNOWN/INTERNAL 이면 엣지가 레코드를 dead-letter 로 보낸다. */
    @Test
    void credentialLookupFailureIsUnavailable() throws Exception {
        verdict = (id, secret) -> {
            throw new DataAccessResourceFailureException("connection refused");
        };
        start(true);

        assertStatus(() -> send(attach(CAMERA, SECRET)), Status.Code.UNAVAILABLE, DeviceAuthInterceptor.UNAVAILABLE_DETAIL);
    }

    /** 클립 스트림은 본문을 받기 전에 거부 — 서비스는 메시지를 하나도 받지 않는다. */
    @Test
    void rejectedClipStreamDeliversNoMessages() throws Exception {
        verdict = (id, secret) -> Outcome.REJECTED;
        start(true);
        CountDownLatch done = new CountDownLatch(1);
        AtomicReference<Throwable> error = new AtomicReference<>();
        StreamObserver<ClipChunk> requests = EdgeEventServiceGrpc.newStub(channel).withInterceptors(attach(CAMERA, "wrong"))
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
        requests.onNext(ClipChunk.newBuilder().setHeader(ClipHeader.newBuilder().setEventId("e-1").setCameraId(CAMERA)
                .setTotalBytes(3)).build());
        requests.onNext(ClipChunk.newBuilder().setData(ByteString.copyFromUtf8("abc")).build());
        requests.onCompleted();

        assertThat(done.await(10, TimeUnit.SECONDS)).isTrue();
        assertThat(Status.fromThrowable(error.get()).getCode()).isEqualTo(Status.Code.UNAUTHENTICATED);
        assertThat(chunks.get()).isZero();
    }

    /** 개발용 끔: 검증 없이 통과, 서비스에는 UNVERIFIED 표시(빈 Context 와 구분). */
    @Test
    void disabledAuthPassesWithAnUnverifiedMarker() throws Exception {
        start(false);

        assertThat(send(attach(null, null)).getAccepted()).isTrue();

        assertThat(checks.get()).isZero();
        assertThat(seen).containsExactly(AuthenticatedDevice.UNVERIFIED_ID);
    }

    /** 비밀번호는 어떤 로그에도 남지 않는다. nginx(loopback peer)가 붙인 x-real-ip 는 로그의 peer 로 쓴다. */
    @Test
    void failureLogsCarryNoSecretAndUseTheForwardedAddressFromNginx(CapturedOutput output) throws Exception {
        verdict = (id, secret) -> Outcome.REJECTED;
        start(true);
        Metadata viaNginx = new Metadata();
        viaNginx.put(DeviceAuthInterceptor.REAL_IP, "203.0.113.7");

        assertStatus(() -> send(attach(CAMERA, SECRET), MetadataUtils.newAttachHeadersInterceptor(viaNginx)),
                Status.Code.UNAUTHENTICATED, DeviceAuthInterceptor.UNAUTHENTICATED_DETAIL);
        for (int i = 0; i < 20; i++) {                                // 이어지는 실패는 요약으로만(창 안에서는 세기만)
            assertStatus(() -> send(attach(CAMERA, "another-secret-value")), Status.Code.UNAUTHENTICATED,
                    DeviceAuthInterceptor.UNAUTHENTICATED_DETAIL);
        }

        String logs = output.getAll();
        assertThat(logs).contains("device authentication failed camera='" + CAMERA + "' peer=203.0.113.7")
                .doesNotContain(SECRET).doesNotContain("another-secret-value");
        assertThat(logs.split("device authentication failed", -1)).hasSize(2);   // 21번 실패에 상세 WARN 1줄
    }

    /** 공격자가 넣은 camera_id 는 출고 형식이 아니면 그대로 찍지 않는다(로그 주입 방지). */
    @Test
    void malformedCameraIdIsNotLoggedVerbatim(CapturedOutput output) throws Exception {
        verdict = (id, secret) -> Outcome.REJECTED;
        start(true);

        assertStatus(() -> send(attach("evil camera' injected=1", SECRET)), Status.Code.UNAUTHENTICATED,
                DeviceAuthInterceptor.UNAUTHENTICATED_DETAIL);

        assertThat(output.getAll()).contains("camera='<invalid>'").doesNotContain("injected").doesNotContain(SECRET);
    }

    @Test
    void forwardedAddressIsIgnoredWhenItIsNotAnAddress(CapturedOutput output) throws Exception {
        verdict = (id, secret) -> Outcome.REJECTED;
        start(true);
        Metadata forged = new Metadata();
        forged.put(DeviceAuthInterceptor.REAL_IP, "1.2.3.4 forged=yes");

        assertStatus(() -> send(attach(CAMERA, SECRET), MetadataUtils.newAttachHeadersInterceptor(forged)),
                Status.Code.UNAUTHENTICATED, DeviceAuthInterceptor.UNAUTHENTICATED_DETAIL);

        assertThat(output.getAll()).contains("peer=127.0.0.1").doesNotContain("forged");
    }

    // ---------------------------------------------------------------- 리뷰 후속: 경계 (실제 interceptor 경로, wire 위)

    /** 비밀번호는 인증에서 끝난다 — 안쪽 interceptor·서비스는 x-device-secret 을 볼 수 없다(개발용 끔에서도). */
    @Test
    void theSecretIsNotVisibleInsideAfterAuthentication() throws Exception {
        start(true);
        send(attach(CAMERA, SECRET));
        assertThat(innerHeaders).singleElement().asString()
                .contains(DeviceAuthInterceptor.CAMERA_ID.name()).doesNotContain(DeviceAuthInterceptor.DEVICE_SECRET.name());

        stop();
        innerHeaders.clear();
        start(false);
        send(attach(CAMERA, SECRET));
        assertThat(innerHeaders).singleElement().asString().doesNotContain(DeviceAuthInterceptor.DEVICE_SECRET.name());
    }

    /** 결정 C 를 wire 에서: 실제 검증기의 동시 검사 상한(1)이 차 있으면 RESOURCE_EXHAUSTED. */
    @Test
    void saturatedRealAuthenticatorIsResourceExhaustedOnTheWire() throws Exception {
        DeviceAuthenticatorTests.CountingEncoder encoder = new DeviceAuthenticatorTests.CountingEncoder(new PlainEncoder());
        CountDownLatch inside = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        encoder.block = () -> {
            inside.countDown();
            try {
                release.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        };
        start(realAuthenticator(new DeviceAuthenticatorTests.FakeStore(), encoder),
                new LastSeenRecorder(new DeviceAuthenticatorTests.FakeStore(), Duration.ofSeconds(60)), true);
        var holder = EdgeEventServiceGrpc.newFutureStub(channel).withInterceptors(attach("cam-holder", SECRET))
                .withDeadlineAfter(10, TimeUnit.SECONDS)
                .sendMetadata(EventDTO.newBuilder().setEventId("e-h").setCameraId("cam-holder").build());
        assertThat(inside.await(10, TimeUnit.SECONDS)).isTrue();     // 유일한 검사 자리를 차지함

        assertStatus(() -> send(attach(CAMERA, SECRET)), Status.Code.RESOURCE_EXHAUSTED,
                DeviceAuthInterceptor.OVERLOADED_DETAIL);

        release.countDown();
        assertThatThrownBy(() -> holder.get(10, TimeUnit.SECONDS))  // 없는 기기 — 자리를 돌려받고 UNAUTHENTICATED
                .hasCauseInstanceOf(StatusRuntimeException.class)
                .satisfies(e -> assertThat(Status.fromThrowable(e.getCause()).getCode())
                        .isEqualTo(Status.Code.UNAUTHENTICATED));
    }

    /** DataAccessException 이 아닌 런타임 예외도 UNAVAILABLE — UNKNOWN 이면 엣지가 레코드를 dead-letter 로 보낸다. */
    @Test
    void anyRuntimeFailureWhileCheckingIsUnavailable() throws Exception {
        DeviceAuthenticatorTests.FakeStore store = new DeviceAuthenticatorTests.FakeStore();
        store.failure = new IllegalStateException("pool closed");
        start(realAuthenticator(store, new DeviceAuthenticatorTests.CountingEncoder(new PlainEncoder())),
                new LastSeenRecorder(store, Duration.ofSeconds(60)), true);

        assertStatus(() -> send(attach(CAMERA, SECRET)), Status.Code.UNAVAILABLE, DeviceAuthInterceptor.UNAVAILABLE_DETAIL);
    }

    /** Error(OOM 등)도 엣지에는 UNAVAILABLE 로 먼저 닫는다(그 뒤 다시 던짐). */
    @Test
    void errorsWhileCheckingAreUnavailableToTheEdge() throws Exception {
        DeviceCredentialStore failing = new DeviceCredentialStore() {
            @Override
            public java.util.Optional<String> secretHash(String cameraId) {
                throw new SimulatedError();
            }

            @Override
            public boolean touchLastSeen(String cameraId, java.time.Instant now, Duration minInterval) {
                return false;
            }
        };
        start(new DeviceAuthenticator(failing, new PlainEncoder(), new DeviceAuthProperties(true, Duration.ofMinutes(1),
                16, 1, Duration.ZERO, Duration.ofSeconds(60))), new LastSeenRecorder(failing, Duration.ofSeconds(60)), true);

        assertStatus(() -> send(attach(CAMERA, SECRET)), Status.Code.UNAVAILABLE, DeviceAuthInterceptor.UNAVAILABLE_DETAIL);
    }

    /** last_seen 기록이 실패해도(DB) 인증된 call 은 막히지 않는다. */
    @Test
    void lastSeenFailureDoesNotBlockTheCall() throws Exception {
        AtomicInteger touches = new AtomicInteger();
        DeviceCredentialStore lastSeenDown = new DeviceCredentialStore() {
            @Override
            public java.util.Optional<String> secretHash(String cameraId) {
                return java.util.Optional.empty();
            }

            @Override
            public boolean touchLastSeen(String cameraId, java.time.Instant now, Duration minInterval) {
                touches.incrementAndGet();
                throw new DataAccessResourceFailureException("db down");
            }
        };
        DeviceAuthenticator authenticator = new DeviceAuthenticator(lastSeenDown, new PlainEncoder(),
                new DeviceAuthProperties(true, Duration.ofMinutes(1), 16, 1, Duration.ZERO, Duration.ofSeconds(60))) {
            @Override
            public Outcome authenticate(String cameraId, String secret) {
                return Outcome.AUTHENTICATED;
            }
        };
        start(authenticator, new LastSeenRecorder(lastSeenDown, Duration.ofSeconds(60)), true);

        assertThat(send(attach(CAMERA, SECRET)).getAccepted()).isTrue();
        assertThat(touches.get()).isEqualTo(1);
        assertThat(seen).containsExactly(CAMERA);
    }

    private static final class SimulatedError extends Error {
        SimulatedError() {
            super("simulated", null, false, false);
        }
    }

    // ---------------------------------------------------------------- helpers

    private void start(boolean enabled) throws Exception {
        DeviceAuthenticator authenticator = new DeviceAuthenticator(new DeviceAuthenticatorTests.FakeStore(),
                new PlainEncoder(), new DeviceAuthProperties(true, Duration.ofMinutes(1), 16, 1, Duration.ZERO,
                Duration.ofSeconds(60))) {
            @Override
            public Outcome authenticate(String cameraId, String secret) {
                checks.incrementAndGet();
                return verdict.apply(cameraId, secret);
            }
        };
        start(authenticator, new LastSeenRecorder(new DeviceAuthenticatorTests.FakeStore(), Duration.ofSeconds(60)),
                enabled);
    }

    /** 실제 interceptor 를 가장 바깥에, 안쪽에는 metadata 를 기록하는 interceptor 를 둔다(Spring 조립과 같은 순서). */
    private void start(DeviceAuthenticator authenticator, LastSeenRecorder lastSeen, boolean enabled) throws Exception {
        DeviceAuthInterceptor interceptor = new DeviceAuthInterceptor(authenticator, lastSeen, enabled);
        ServerInterceptor innerRecorder = new ServerInterceptor() {
            @Override
            public <ReqT, RespT> ServerCall.Listener<ReqT> interceptCall(ServerCall<ReqT, RespT> call, Metadata headers,
                                                                         ServerCallHandler<ReqT, RespT> next) {
                innerHeaders.add(headers.keys().toString());
                return next.startCall(call, headers);
            }
        };
        // ServerInterceptors.intercept: 마지막 인자가 가장 바깥(먼저 호출)
        server = ServerBuilder.forPort(0)
                .addService(ServerInterceptors.intercept(new RecordingService(), innerRecorder, interceptor))
                .build().start();
        channel = ManagedChannelBuilder.forAddress("127.0.0.1", server.getPort()).usePlaintext().build();
    }

    /** 실제 검증기(형식 검사·캐시·Semaphore) — 상한·장애를 wire 에서 본다. */
    private DeviceAuthenticator realAuthenticator(DeviceAuthenticatorTests.FakeStore store,
                                                  DeviceAuthenticatorTests.CountingEncoder encoder) {
        return new DeviceAuthenticator(store, encoder, new DeviceAuthProperties(true, Duration.ofMinutes(1), 16, 1,
                Duration.ZERO, Duration.ofSeconds(60)));
    }

    private Ack send(ClientInterceptor... interceptors) {
        return EdgeEventServiceGrpc.newBlockingStub(channel).withInterceptors(interceptors)
                .withDeadlineAfter(10, TimeUnit.SECONDS)
                .sendMetadata(EventDTO.newBuilder().setEventId("e-1").setCameraId(CAMERA).build());
    }

    private static ClientInterceptor attach(String cameraId, String secret) {
        return DeviceTestCredentials.attach(cameraId, secret);
    }

    private static void assertStatus(Runnable call, Status.Code code, String detail) {
        assertThatThrownBy(call::run).isInstanceOfSatisfying(StatusRuntimeException.class, e -> {
            assertThat(e.getStatus().getCode()).isEqualTo(code);
            assertThat(e.getStatus().getDescription()).isEqualTo(detail);
        });
    }

    /** DeviceContext 를 기록하고 accepted 를 돌려주는 서비스. */
    private final class RecordingService extends EdgeEventServiceGrpc.EdgeEventServiceImplBase {

        @Override
        public void sendMetadata(EventDTO request, StreamObserver<Ack> response) {
            seen.add(DeviceContext.current().map(AuthenticatedDevice::cameraId).orElse("<none>"));
            response.onNext(Ack.newBuilder().setAccepted(true).build());
            response.onCompleted();
        }

        @Override
        public StreamObserver<ClipChunk> streamVideoClip(StreamObserver<Ack> response) {
            return new StreamObserver<>() {
                @Override
                public void onNext(ClipChunk value) {
                    chunks.incrementAndGet();
                }

                @Override
                public void onError(Throwable t) {
                }

                @Override
                public void onCompleted() {
                    response.onNext(Ack.newBuilder().setAccepted(true).build());
                    response.onCompleted();
                }
            };
        }
    }

    private static final class PlainEncoder implements PasswordEncoder {

        @Override
        public String encode(CharSequence raw) {
            return "{plain}" + raw;
        }

        @Override
        public boolean matches(CharSequence raw, String encoded) {
            return encoded.equals(encode(raw));
        }
    }
}
