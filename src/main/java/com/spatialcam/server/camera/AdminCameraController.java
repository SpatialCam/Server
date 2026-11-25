package com.spatialcam.server.camera;

import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 운영자(ADMIN) 의 기기 출고. 이 클래스는 {@link CameraService} 만 안다.
 *
 * <pre>
 *   POST /api/admin/cameras   {cameraId} → 201 {cameraId, deviceSecret}
 * </pre>
 * deviceSecret 은 이 응답에만 평문으로 존재한다 — 기기에 인쇄하고, 다시 조회할 방법은 없다(잃어버리면 재출고 기능이 필요,
 * 범위 밖).
 */
@RestController
@RequestMapping("/api/admin/cameras")
@RequiredArgsConstructor
public class AdminCameraController {

    private final CameraService cameras;

    public record ProvisionRequest(String cameraId) {
    }

    public record ProvisionResponse(String cameraId, String deviceSecret) {
    }

    @PostMapping
    public ResponseEntity<ProvisionResponse> provision(@RequestBody ProvisionRequest req) {
        CameraService.Provisioned p = cameras.provision(req == null ? null : req.cameraId());
        return ResponseEntity.status(HttpStatus.CREATED).body(new ProvisionResponse(p.cameraId(), p.deviceSecret()));
    }
}
