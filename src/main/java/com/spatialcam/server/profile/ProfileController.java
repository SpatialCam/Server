package com.spatialcam.server.profile;

import java.net.URI;
import java.time.Instant;
import java.util.List;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.spatialcam.server.auth.CurrentUser;
import com.spatialcam.server.common.InvalidRequestException;

import lombok.RequiredArgsConstructor;

/**
 * 등록된 사람 관리 (설계문서 ProfileController). USER 만 (SecurityConfig) — 운영자는 얼굴 데이터에 접근하지 않는다.
 * 이 클래스는 {@link ProfileService} 만 안다 — HTTP ↔ 서비스 호출 변환과 요청자 id 전달({@link CurrentUser})만 한다.
 * 내 카메라의 것만 보이고, 남의 프로필 id 로 요청하면 404.
 *
 * <pre>
 *   GET    /api/profiles                      목록
 *   POST   /api/profiles                      이름 등록 {name, unknownEventIds}      → 201
 *   PATCH  /api/profiles/{id}                 이름 변경 {name}
 *   POST   /api/profiles/{id}/unknowns        기존 사람에 Unknown 추가 {unknownEventIds}
 *   GET    /api/profiles/{id}/unknowns        합쳐진 후보 사진 목록 (최근 감지부터, 대표 사진 표시)
 *   DELETE /api/profiles/{id}/unknowns/{eventId}  합쳐진 후보 하나 빼기 → 다시 후보로 (마지막 하나·남은 벡터 없음 409)
 *   PUT    /api/profiles/{id}/snapshot        대표 사진 고르기 {eventId} (사진 없음 409)
 *   DELETE /api/profiles/{id}/snapshot        대표 사진 자동으로 (가장 최근 사진)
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
     * @param crop 그 사진 위의 원형 영역 — 키가 없거나 null 이면 영역 없음(지움). 대시보드: 새 사진 고르기 = {eventId},
     *             영역 저장 = {eventId, crop}, 기본으로 = {eventId, crop: null}
     */
    public record PinRequest(String eventId, CropRequest crop) {
    }

    /** 정규화 사각형 [0, 1]. 검사는 {@link SnapshotCrop#checked}. */
    public record CropRequest(Double x, Double y, Double w, Double h) {
    }

    /**
     * 합쳐진 후보 하나.
     *
     * @param snapshotUrl    presigned URL. 사진이 아직 없으면 null
     * @param representative 지금 이 사람의 대표 사진이 이 후보의 것
     */
    public record LinkedUnknownView(String eventId, String localId, Instant detectedAt, String snapshotUrl,
                                    boolean representative) {

        static LinkedUnknownView from(ProfileService.LinkedCandidateResult c) {
            return new LinkedUnknownView(c.eventId(), c.localId(), c.detectedAt(), c.snapshotUrl(), c.representative());
        }
    }

    /**
     * 응답 JSON. 서비스 결과와 필드가 같아도 따로 두는 이유: 대시보드와의 API 계약을 서비스 내부 변경과 분리.
     *
     * @param version 마지막 변경 version (엣지 동기화 기준값 — 화면에는 진단용)
     * @param snapshotPinned 대표 사진을 사용자가 골랐다(false = 자동, 가장 최근 사진)
     * @param snapshotCrop   대표 사진 위의 원형 영역 {x, y, w, h}(사진 크기 기준 0–1). 없으면 null — 키는 항상 있다(옛 서버 감지용)
     */
    public record ProfileView(String profileId, String cameraId, String name, String snapshotUrl,
                              List<String> localIds, long version, Instant createdAt, Instant updatedAt,
                              boolean snapshotPinned, SnapshotCrop snapshotCrop) {

        static ProfileView from(ProfileResult p) {
            return new ProfileView(p.profileId(), p.cameraId(), p.name(), p.snapshotUrl(),
                    p.localIds(), p.version(), p.createdAt(), p.updatedAt(), p.snapshotPinned(), p.snapshotCrop());
        }
    }

    @GetMapping
    public List<ProfileView> list(Authentication auth) {
        return profiles.list(CurrentUser.id(auth)).stream().map(ProfileView::from).toList();
    }

    @PostMapping
    public ResponseEntity<ProfileView> register(Authentication auth, @RequestBody RegisterRequest req) {
        ProfileResult p = profiles.register(CurrentUser.id(auth), body(req).name(), req.unknownEventIds());
        return ResponseEntity.created(URI.create("/api/profiles/" + p.profileId())).body(ProfileView.from(p));
    }

    @PatchMapping("/{id}")
    public ProfileView rename(Authentication auth, @PathVariable String id, @RequestBody RenameRequest req) {
        return ProfileView.from(profiles.rename(CurrentUser.id(auth), id, body(req).name()));
    }

    @PostMapping("/{id}/unknowns")
    public ProfileView attach(Authentication auth, @PathVariable String id, @RequestBody AttachRequest req) {
        return ProfileView.from(profiles.attach(CurrentUser.id(auth), id, body(req).unknownEventIds()));
    }

    @GetMapping("/{id}/unknowns")
    public List<LinkedUnknownView> linked(Authentication auth, @PathVariable String id) {
        return profiles.listLinked(CurrentUser.id(auth), id).stream().map(LinkedUnknownView::from).toList();
    }

    @PutMapping("/{id}/snapshot")
    public ProfileView pinSnapshot(Authentication auth, @PathVariable String id, @RequestBody PinRequest req) {
        PinRequest pin = body(req);
        CropRequest c = pin.crop();
        SnapshotCrop crop = c == null ? null : SnapshotCrop.checked(c.x(), c.y(), c.w(), c.h());
        return ProfileView.from(profiles.pinSnapshot(CurrentUser.id(auth), id, pin.eventId(), crop));
    }

    @DeleteMapping("/{id}/snapshot")
    public ProfileView unpinSnapshot(Authentication auth, @PathVariable String id) {
        return ProfileView.from(profiles.unpinSnapshot(CurrentUser.id(auth), id));
    }

    @DeleteMapping("/{id}/unknowns/{eventId}")
    public ProfileView detach(Authentication auth, @PathVariable String id, @PathVariable String eventId) {
        return ProfileView.from(profiles.detach(CurrentUser.id(auth), id, eventId));
    }

    @DeleteMapping("/{id}")
    public ResponseEntity<Void> delete(Authentication auth, @PathVariable String id) {
        profiles.delete(CurrentUser.id(auth), id);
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