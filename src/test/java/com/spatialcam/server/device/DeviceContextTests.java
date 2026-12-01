package com.spatialcam.server.device;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;

import com.spatialcam.server.device.DeviceContext.AuthenticatedDevice;

import io.grpc.Context;
import io.grpc.Status;

/**
 * 본문 camera_id 비교(계약 1절 4번): 같으면 통과, 다르면 PERMISSION_DENIED, interceptor 를 거치지 않았으면(빈 Context) 닫힌 쪽으로
 * UNAUTHENTICATED, 개발용 인증 끔 표시면 비교하지 않음.
 */
class DeviceContextTests {

    @Test
    void sameCameraPasses() {
        assertThat(checkAs(new AuthenticatedDevice("cam-1"), "cam-1")).isEmpty();
    }

    @Test
    void otherCameraIsPermissionDenied() {
        Optional<Status> s = checkAs(new AuthenticatedDevice("cam-1"), "cam-2");

        assertThat(s).get().extracting(Status::getCode).isEqualTo(Status.Code.PERMISSION_DENIED);
        assertThat(s.get().getDescription()).isEqualTo(DeviceContext.MISMATCH_DETAIL).doesNotContain("cam-");
        assertThat(checkAs(new AuthenticatedDevice("cam-1"), "")).get().extracting(Status::getCode)
                .isEqualTo(Status.Code.PERMISSION_DENIED);
    }

    @Test
    void missingContextFailsClosed() {
        assertThat(DeviceContext.checkCamera("cam-1")).get().extracting(Status::getCode)
                .isEqualTo(Status.Code.UNAUTHENTICATED);
        assertThat(DeviceContext.current()).isEmpty();
    }

    @Test
    void unverifiedDevelopmentMarkerSkipsTheComparison() {
        assertThat(checkAs(AuthenticatedDevice.UNVERIFIED, "any-camera")).isEmpty();
        assertThat(AuthenticatedDevice.UNVERIFIED.verified()).isFalse();
    }

    private static Optional<Status> checkAs(AuthenticatedDevice device, String bodyCameraId) {
        AtomicReference<Optional<Status>> result = new AtomicReference<>();
        Context.current().withValue(DeviceContext.KEY, device).run(() -> result.set(DeviceContext.checkCamera(bodyCameraId)));
        return result.get();
    }
}
