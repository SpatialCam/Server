package com.spatialcam.server.camera;

import java.time.Instant;
import java.util.List;

import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 사용자(USER) 의 카메라. 이 클래스는 {@link CameraService} 만 안다.
 *
 * <pre>
 *   GET  /api/cameras   내 카메라 목록 [{cameraId, claimedAt, lastSeenAt}]
 *   POST /api/cameras   {cameraId, deviceSecret} — 기기에 인쇄된 값으로 내 계정에 등록 (201 새로 / 200 이미 내 것)
 * </pre>
 */
@RestController
@RequestMapping("/api/cameras")
@RequiredArgsConstructor
public class CameraController {

    private final CameraService cameras;

    public record ClaimRequest(String cameraId, String deviceSecret) {
    }

    /** @param lastSeenAt 기기의 마지막 연결(인증 성공) 시각, null = 한 번도 안 옴. 필드 추가 — 기존 클라이언트는 무시하면 된다 */
    public record CameraView(String cameraId, Instant claimedAt, Instant lastSeenAt) {
        static CameraView from(CameraService.CameraResult c) {
            return new CameraView(c.cameraId(), c.claimedAt(), c.lastSeenAt());
        }
    }

    @GetMapping
    public List<CameraView> list(Authentication authentication) {
        return cameras.list(authentication.getName()).stream().map(CameraView::from).toList();
    }

    @PostMapping
    public ResponseEntity<CameraView> claim(Authentication authentication, @RequestBody ClaimRequest req,
                                            HttpServletRequest http) {
        CameraService.Claimed claimed = cameras.claim(authentication.getName(),
                req == null ? null : req.cameraId(), req == null ? null : req.deviceSecret(), http.getRemoteAddr());
        return ResponseEntity.status(claimed.newlyClaimed() ? HttpStatus.CREATED : HttpStatus.OK)
                .body(CameraView.from(claimed.camera()));
    }
}
