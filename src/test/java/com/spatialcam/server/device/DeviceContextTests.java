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

    // ---------------------------------------------------------------- event_id 접두어 (사용자 결정 12-03 (A))

    @Test
    void eventIdWithTheOwnCameraPrefixPasses() {
        assertThat(eventIdAs(new AuthenticatedDevice("cam-1"), "cam-1-1764800000000-7")).isEmpty();
        assertThat(eventIdAs(new AuthenticatedDevice("cam-1"), "cam-1-x")).isEmpty();
    }

    /** 구분자까지 비교 — cam-1 이 cam-10 의 id 를, cam-10 이 cam-1 의 id 를 통과시키지 않는다. 접두어만 있는 id·다른 카메라 id 도 거부. */
    @Test
    void eventIdOfAnotherCameraIsPermissionDeniedUpToTheSeparator() {
        AuthenticatedDevice cam1 = new AuthenticatedDevice("cam-1");
        for (String id : new String[] {"cam-10-1764800000000-7", "cam-2-1", "cam-1", "cam-1-", "cam-1_1", "xcam-1-1", "", "1"}) {
            Optional<Status> s = eventIdAs(cam1, id);
            assertThat(s).as(id).get().extracting(Status::getCode).isEqualTo(Status.Code.PERMISSION_DENIED);
            assertThat(s.get().getDescription()).isEqualTo(DeviceContext.FOREIGN_ID_DETAIL).doesNotContain("cam-");
        }
        assertThat(eventIdAs(new AuthenticatedDevice("cam-10"), "cam-1-1764800000000-7")).get()
                .extracting(Status::getCode).isEqualTo(Status.Code.PERMISSION_DENIED);
        assertThat(eventIdAs(new AuthenticatedDevice("cam-10"), "cam-10-1")).isEmpty();
    }

    @Test
    void eventIdCheckFailsClosedWithoutContextAndIsSkippedWhenAuthIsOff() {
        assertThat(DeviceContext.checkEventId("cam-1-1")).get().extracting(Status::getCode)
                .isEqualTo(Status.Code.UNAUTHENTICATED);
        assertThat(eventIdAs(AuthenticatedDevice.UNVERIFIED, "anything")).isEmpty();
    }

    private static Optional<Status> eventIdAs(AuthenticatedDevice device, String eventId) {
        AtomicReference<Optional<Status>> result = new AtomicReference<>();
        Context.current().withValue(DeviceContext.KEY, device).run(() -> result.set(DeviceContext.checkEventId(eventId)));
        return result.get();
    }

    private static Optional<Status> checkAs(AuthenticatedDevice device, String bodyCameraId) {
        AtomicReference<Optional<Status>> result = new AtomicReference<>();
        Context.current().withValue(DeviceContext.KEY, device).run(() -> result.set(DeviceContext.checkCamera(bodyCameraId)));
        return result.get();
    }
}
