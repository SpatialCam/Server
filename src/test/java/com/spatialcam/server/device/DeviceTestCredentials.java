package com.spatialcam.server.device;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.password.PasswordEncoder;

import io.grpc.ClientInterceptor;
import io.grpc.Context;
import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import io.grpc.Metadata;
import io.grpc.stub.MetadataUtils;

/**
 * gRPC 를 부르는 테스트의 기기 자격 증명 — 엣지처럼 모든 call 에 x-camera-id / x-device-secret 을 붙인다.
 * 카메라 행은 출고(CameraService.provision)와 같은 모양(주인 없음, bcrypt 해시)으로 upsert 한다 — 테스트 클래스가 같은 DB 를
 * 써도 멱등.
 */
public final class DeviceTestCredentials {

    /** 기존 gRPC 테스트들이 쓰는 camera_id. */
    public static final String CAMERA = "cam-test";
    /** base64url 24자 — 서버 발급 형식. 테스트 전용 값. */
    public static final String SECRET = "dGVzdC1kZXZpY2Utc2VjcmV0";

    private DeviceTestCredentials() {
    }

    public static void provision(JdbcClient jdbc, PasswordEncoder encoder, String cameraId, String secret) {
        jdbc.sql("""
                        insert into cameras (camera_id, secret_hash) values (:camera, :hash)
                        on conflict (camera_id) do update set secret_hash = excluded.secret_hash
                        """)
                .param("camera", cameraId)
                .param("hash", encoder.encode(secret))
                .update();
    }

    public static ClientInterceptor attach(String cameraId, String secret) {
        Metadata headers = new Metadata();
        if (cameraId != null) {
            headers.put(DeviceAuthInterceptor.CAMERA_ID, cameraId);
        }
        if (secret != null) {
            headers.put(DeviceAuthInterceptor.DEVICE_SECRET, secret);
        }
        return MetadataUtils.newAttachHeadersInterceptor(headers);
    }

    /**
     * gRPC 전송을 건너뛰고 서비스 메서드를 직접 부르는 테스트용 — interceptor 가 인증 뒤 넣는 것과 같은 Context 안에서 실행한다.
     * (서비스의 본문 camera_id 비교는 Context 가 비면 닫힌 쪽으로 실패한다.)
     */
    public static void runAs(String cameraId, Runnable call) {
        Context.current().withValue(DeviceContext.KEY, new DeviceContext.AuthenticatedDevice(cameraId)).run(call);
    }

    /** {@link #CAMERA} 로 출고하고 그 자격 증명을 붙이는 평문 채널(엣지 GRPC_TLS=0 과 같은 경로). */
    public static ManagedChannel provisionedChannel(JdbcClient jdbc, PasswordEncoder encoder, int port) {
        provision(jdbc, encoder, CAMERA, SECRET);
        return ManagedChannelBuilder.forAddress("127.0.0.1", port).usePlaintext()   // 서버 bind 기본 = loopback(IPv4)
                .intercept(attach(CAMERA, SECRET)).build();
    }
}
