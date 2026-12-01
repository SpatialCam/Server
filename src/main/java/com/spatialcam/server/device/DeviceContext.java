package com.spatialcam.server.device;

import java.util.Optional;

import io.grpc.Context;
import io.grpc.Status;

/**
 * 인증된 엣지 기기를 gRPC 서비스로 넘기는 통로 — {@link DeviceAuthInterceptor} 가 call 의 {@link Context} 에 넣고, 서비스는 여기서만
 * 읽는다. unary·client-streaming 모두 listener 콜백마다 이 Context 가 붙는다(Contexts.interceptCall).
 *
 * <h2>사람 경로와 섞지 않는다 (사용자 요구, 2026-12-01)</h2>
 * 기기 신원은 gRPC Context 에만 있고 Spring Security 의 SecurityContext(사람 principal, REST 전용)에는 넣지 않는다. 반대로 REST
 * 요청 스레드에는 이 Context 값이 없다 — 서비스 계층이 두 신원을 섞어 쓸 길이 구조상 없다. device 패키지는 auth 패키지·
 * SecurityContextHolder 를 참조하지 않는다(SecurityPathSeparationTests 가 고정).
 */
public final class DeviceContext {

    static final Context.Key<AuthenticatedDevice> KEY = Context.key("spatialcam.authenticated-device");

    private DeviceContext() {
    }

    static final String MISMATCH_DETAIL = "camera_id does not match the authenticated device";

    /** 지금 gRPC call 의 인증된 기기. interceptor 를 거치지 않은 스레드(REST 등)에서는 empty. */
    public static Optional<AuthenticatedDevice> current() {
        return Optional.ofNullable(KEY.get());
    }

    /**
     * 메시지 본문의 camera_id(EventDTO.camera_id, 클립 헤더 camera_id, ProfileChangesRequest.camera_id)가 인증된 기기와 같은지.
     * 본문을 읽는 서비스가 저장 전에 부른다.
     *
     * @return empty = 통과. 아니면 call 을 끝낼 상태:
     *         <ul>
     *           <li>다르면 <b>PERMISSION_DENIED</b> — 인증은 됐으나 남의 camera_id(계약 1절 4번). 엣지는 그 레코드만 dead-letter.</li>
     *           <li>Context 가 비었으면(interceptor 를 거치지 않음 — 설정 결함) UNAUTHENTICATED. 닫힌 쪽으로 실패한다: 엣지는
     *               보관하고 기다리므로 데이터를 잃지 않는다.</li>
     *           <li>개발용 인증 끔({@link AuthenticatedDevice#UNVERIFIED})이면 비교하지 않는다.</li>
     *         </ul>
     */
    public static Optional<Status> checkCamera(String bodyCameraId) {
        AuthenticatedDevice device = KEY.get();
        if (device == null) {
            return Optional.of(Status.UNAUTHENTICATED.withDescription(DeviceAuthInterceptor.UNAUTHENTICATED_DETAIL));
        }
        if (!device.verified() || device.cameraId().equals(bodyCameraId)) {
            return Optional.empty();
        }
        return Optional.of(Status.PERMISSION_DENIED.withDescription(MISMATCH_DETAIL));
    }

    /**
     * @param cameraId 인증된 camera_id. {@link #UNVERIFIED_ID} 는 개발용 인증 끔 상태 표시
     */
    public record AuthenticatedDevice(String cameraId) {

        /** 인증을 끈 개발 모드에서 interceptor 가 넣는 표시 — 본문 camera_id 비교를 건너뛴다(빈 Context 와 구분: 빈 것은 거부). */
        public static final String UNVERIFIED_ID = "";

        static final AuthenticatedDevice UNVERIFIED = new AuthenticatedDevice(UNVERIFIED_ID);

        public boolean verified() {
            return !UNVERIFIED_ID.equals(cameraId);
        }
    }
}
