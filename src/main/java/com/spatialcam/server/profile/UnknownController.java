package com.spatialcam.server.profile;

import java.time.Instant;
import java.util.List;

import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.spatialcam.server.auth.CurrentUser;
import lombok.RequiredArgsConstructor;

/**
 * GET /api/unknowns — 내 카메라의, 아직 이름이 없는 사람 후보 (등록 화면의 목록). USER 만.
 * 이 클래스는 {@link ProfileService} 만 안다 — 후보 조회·제안 조합·링크 생성은 서비스가 한다.
 */
@RestController
@RequestMapping("/api/unknowns")
@RequiredArgsConstructor
public class UnknownController {

    private final ProfileService profiles;

    /** @param name 서버에 등록된 프로필이면 이름, 엣지 로컬 id(다른 unknown-N)면 null */
    public record SuggestionView(String profileId, String name, float score) {
    }

    /** @param snapshotUrl presigned URL. 스냅샷이 아직 업로드 전이거나 없으면 null */
    public record UnknownView(String eventId, String cameraId, String localId, Instant detectedAt,
                              String snapshotUrl, SuggestionView suggestion) {

        static UnknownView from(CandidateResult c) {
            CandidateResult.Suggestion s = c.suggestion();
            return new UnknownView(c.eventId(), c.cameraId(), c.localId(), c.detectedAt(), c.snapshotUrl(),
                    s == null ? null : new SuggestionView(s.profileId(), s.name(), s.score()));
        }
    }

    @GetMapping
    public List<UnknownView> list(Authentication auth, @RequestParam(defaultValue = "50") int limit) {
        return profiles.listCandidates(CurrentUser.id(auth), limit).stream().map(UnknownView::from).toList();
    }
}