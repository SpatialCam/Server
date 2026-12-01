package com.spatialcam.server.device;

import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.time.Duration;
import java.util.regex.Pattern;

import org.springframework.core.Ordered;

import com.spatialcam.server.device.DeviceAuthenticator.Outcome;
import com.spatialcam.server.device.DeviceContext.AuthenticatedDevice;

import io.grpc.Context;
import io.grpc.Contexts;
import io.grpc.Grpc;
import io.grpc.Metadata;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import io.grpc.Status;

/**
 * 엣지 gRPC 기기 인증 (design/edge/grpc_security.md). <b>모든 call</b>에 적용된다 — 서비스 이름으로 면제하지 않는다(deny by
 * default). 그래서 새 서비스(ProfileSyncService 등)는 등록만 하면 같은 인증을 탄다. health·reflection 도 예외가 아니다.
 *
 * <h2>상태 코드 계약 (엣지가 이것으로 분기한다)</h2>
 * <ul>
 *   <li><b>UNAUTHENTICATED</b> — 기기 자격 증명 문제 전부(없음·틀림·모르는 camera_id·형식 오류). 이유는 구분하지 않는다(문구 고정).
 *       엣지: 보관 + 긴 backoff.</li>
 *   <li><b>RESOURCE_EXHAUSTED</b> — 비밀번호 검사가 몰려 자리가 없음(사용자 결정 C). 엣지: 일시 장애.</li>
 *   <li><b>UNAVAILABLE</b> — 자격 증명을 읽지 못함(DB 장애 등). 다른 코드로 내면 엣지가 레코드를 dead-letter 로 보낸다.</li>
 *   <li>PERMISSION_DENIED(본문 camera_id ≠ 인증된 기기)는 여기가 아니라 본문을 읽는 서비스가 낸다 — {@link DeviceContext}.</li>
 * </ul>
 * 거부는 예외를 던지지 않고 call 을 바로 닫는다 — 헤더 시점이라 서비스는 메시지를 하나도 받지 않는다(클립 스트림은 본문을
 * 받기 전에 거부된다). 예외 핸들러 순서와도 무관하다.
 *
 * <h2>사람 경로와 분리</h2>
 * 이 interceptor 는 x-camera-id / x-device-secret 만 본다. authorization 헤더·인증 쿠키(사람 JWT)는 읽지 않으므로 gRPC 에서 아무
 * 효력이 없다. 반대로 REST(서블릿 필터 체인)는 이 헤더를 모른다.
 *
 * <h2>개발용 끔 (사용자 결정 E)</h2>
 * 끄면 검사 없이 통과시키되 {@link AuthenticatedDevice#UNVERIFIED} 를 넣는다 — 서비스의 본문 비교가 "interceptor 를 안 거침"(빈
 * Context, 거부)과 "개발 모드"(통과)를 구분할 수 있게. 끄는 것은 loopback bind 일 때만 기동이 허용된다({@link DeviceAuthConfig}).
 */
public class DeviceAuthInterceptor implements ServerInterceptor, Ordered {

    public static final Metadata.Key<String> CAMERA_ID =
            Metadata.Key.of("x-camera-id", Metadata.ASCII_STRING_MARSHALLER);
    public static final Metadata.Key<String> DEVICE_SECRET =
            Metadata.Key.of("x-device-secret", Metadata.ASCII_STRING_MARSHALLER);
    /** nginx 가 붙이는 원래 클라이언트 주소(로그용). peer 가 loopback(= nginx)일 때만 믿는다. */
    static final Metadata.Key<String> REAL_IP = Metadata.Key.of("x-real-ip", Metadata.ASCII_STRING_MARSHALLER);

    static final String UNAUTHENTICATED_DETAIL = "device authentication failed";
    static final String OVERLOADED_DETAIL = "device authentication busy, retry later";
    static final String UNAVAILABLE_DETAIL = "device authentication temporarily unavailable";

    private static final Pattern IP = Pattern.compile("[0-9A-Fa-f:.]{1,45}");
    private static final ServerCall.Listener<?> NOOP = new ServerCall.Listener<>() {
    };

    private final DeviceAuthenticator authenticator;
    private final LastSeenRecorder lastSeen;
    private final boolean enabled;
    private final DeviceAuthLog log;

    public DeviceAuthInterceptor(DeviceAuthenticator authenticator, LastSeenRecorder lastSeen, boolean enabled) {
        this(authenticator, lastSeen, enabled, new DeviceAuthLog(Duration.ofSeconds(60), System::nanoTime));
    }

    DeviceAuthInterceptor(DeviceAuthenticator authenticator, LastSeenRecorder lastSeen, boolean enabled,
                          DeviceAuthLog log) {
        this.authenticator = authenticator;
        this.lastSeen = lastSeen;
        this.enabled = enabled;
        this.log = log;
    }

    /** 가장 바깥 — 인증 전에는 어떤 interceptor·서비스 코드도 돌지 않는다. */
    @Override
    public int getOrder() {
        return Ordered.HIGHEST_PRECEDENCE;
    }

    @Override
    public <ReqT, RespT> ServerCall.Listener<ReqT> interceptCall(ServerCall<ReqT, RespT> call, Metadata headers,
                                                                 ServerCallHandler<ReqT, RespT> next) {
        if (!enabled) {
            headers.discardAll(DEVICE_SECRET);   // 개발 모드에서도 안쪽으로 넘기지 않는다
            return Contexts.interceptCall(Context.current().withValue(DeviceContext.KEY, AuthenticatedDevice.UNVERIFIED),
                    call, headers, next);
        }
        String cameraId = headers.get(CAMERA_ID);
        Outcome outcome;
        try {
            outcome = authenticator.authenticate(cameraId, headers.get(DEVICE_SECRET));
        } catch (Throwable t) {
            // DB 장애 등 — 기기 탓이 아니다. UNKNOWN/INTERNAL 이면 엣지가 dead-letter 로 보내므로 일시 장애로 낸다.
            // Error(OOM 등)도 먼저 UNAVAILABLE 로 닫고(엣지에 UNKNOWN 이 가지 않게) 그 다음 다시 던진다
            log.unavailable(t);
            ServerCall.Listener<ReqT> closed = close(call, Status.UNAVAILABLE.withDescription(UNAVAILABLE_DETAIL));
            if (t instanceof Error error) {
                throw error;
            }
            return closed;
        }
        switch (outcome) {
            case AUTHENTICATED -> {
                log.authenticated(cameraId);
                lastSeen.seen(cameraId);   // 기기마다 간격에 한 번만 DB 에 쓴다, 실패는 삼킨다
                // 비밀번호는 여기서 끝 — 안쪽 interceptor·서비스·예외 핸들러가 metadata 로 다시 볼 수 없게 지운다
                headers.discardAll(DEVICE_SECRET);
                Context ctx = Context.current().withValue(DeviceContext.KEY, new AuthenticatedDevice(cameraId));
                return Contexts.interceptCall(ctx, call, headers, next);
            }
            case OVERLOADED -> {
                log.overloaded();
                return close(call, Status.RESOURCE_EXHAUSTED.withDescription(OVERLOADED_DETAIL));
            }
            default -> {
                log.rejected(cameraId, peer(call, headers));
                return close(call, Status.UNAUTHENTICATED.withDescription(UNAUTHENTICATED_DETAIL));
            }
        }
    }

    @SuppressWarnings("unchecked")
    private static <ReqT> ServerCall.Listener<ReqT> close(ServerCall<ReqT, ?> call, Status status) {
        call.close(status, new Metadata());
        return (ServerCall.Listener<ReqT>) NOOP;
    }

    /** 로그용 클라이언트 주소. nginx 뒤에서는 peer 가 127.0.0.1 이므로 그때만 x-real-ip 를 믿는다. */
    static String peer(ServerCall<?, ?> call, Metadata headers) {
        SocketAddress remote = call.getAttributes().get(Grpc.TRANSPORT_ATTR_REMOTE_ADDR);
        if (!(remote instanceof InetSocketAddress inet) || inet.getAddress() == null) {
            return "?";
        }
        if (inet.getAddress().isLoopbackAddress()) {
            String real = headers.get(REAL_IP);
            if (real != null && IP.matcher(real).matches()) {
                return real;
            }
        }
        return inet.getAddress().getHostAddress();
    }
}
