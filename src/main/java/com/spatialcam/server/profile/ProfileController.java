package com.spatialcam.server.profile;

import java.net.URI;
import java.time.Instant;
import java.util.List;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.spatialcam.server.common.InvalidRequestException;

import lombok.RequiredArgsConstructor;

/**
 * 등록된 사람 관리 (설계문서 ProfileController). 전부 Bearer 토큰 필요 (SecurityConfig: /api/**).
 * 이 클래스는 {@link ProfileService} 만 안다 — HTTP ↔ 서비스 호출 변환만 한다.
 *
 * <pre>
 *   GET    /api/profiles                      목록
 *   POST   /api/profiles                      이름 등록 {name, unknownEventIds}      → 201
 *   PATCH  /api/profiles/{id}                 이름 변경 {name}
 *   POST   /api/profiles/{id}/unknowns        기존 사람에 Unknown 추가 {unknownEventIds}
 *   DELETE /api/profiles/{id}                 삭제(tombstone)                        → 204
 * </pre>
 */
@RestController
@RequestMapping("/api/profiles")
@RequiredArgsConstructor
public class ProfileController {

    private final ProfileService profiles;

    public record RegisterRequest(String name, List<String> unknownEventIds) {
    }

    public record RenameRequest(String name) {
    }

    public record AttachRequest(List<String> unknownEventIds) {
    }

    /**
     * 응답 JSON. 서비스 결과와 필드가 같아도 따로 두는 이유: 대시보드와의 API 계약을 서비스 내부 변경과 분리.
     *
     * @param version 마지막 변경 version (엣지 동기화 기준값 — 화면에는 진단용)
     */
    public record ProfileView(String profileId, String cameraId, String name, String snapshotUrl,
                              List<String> localIds, long version, Instant createdAt, Instant updatedAt) {

        static ProfileView from(ProfileResult p) {
            return new ProfileView(p.profileId(), p.cameraId(), p.name(), p.snapshotUrl(),
                    p.localIds(), p.version(), p.createdAt(), p.updatedAt());
        }
    }

    @GetMapping
    public List<ProfileView> list() {
        return profiles.list().stream().map(ProfileView::from).toList();
    }

    @PostMapping
    public ResponseEntity<ProfileView> register(@RequestBody RegisterRequest req) {
        ProfileResult p = profiles.register(body(req).name(), req.unknownEventIds());
        return ResponseEntity.created(URI.create("/api/profiles/" + p.profileId())).body(ProfileView.from(p));
    }

    @PatchMapping("/{id}")
    public ProfileView rename(@PathVariable String id, @RequestBody RenameRequest req) {
        return ProfileView.from(profiles.rename(id, body(req).name()));
    }

    @PostMapping("/{id}/unknowns")
    public ProfileView attach(@PathVariable String id, @RequestBody AttachRequest req) {
        return ProfileView.from(profiles.attach(id, body(req).unknownEventIds()));
    }

    @DeleteMapping("/{id}")
    public ResponseEntity<Void> delete(@PathVariable String id) {
        profiles.delete(id);
        return ResponseEntity.noContent().build();
    }

    /** JSON 리터럴 null 본문 → 400 (그냥 두면 NPE → 500). */
    private static <T> T body(T req) {
        if (req == null) {
            throw new InvalidRequestException("request body is required");
        }
        return req;
    }
}