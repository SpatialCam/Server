package com.spatialcam.server.profile;

import java.time.Instant;
import java.util.List;

import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.spatialcam.server.auth.CurrentUser;
import lombok.RequiredArgsConstructor;

/**
 * GET /api/unknowns — 내 카메라의, 아직 이름이 없는 사람 후보 (등록 화면의 목록). USER 만.
 * GET /api/unknowns/{eventId}/frame — 그 후보의 전체 장면(대표 프레임 링크 + 위치). 없으면 404.
 * 이 클래스는 서비스({@link ProfileService}, {@link CandidateFrameService})만 안다 — 조회·제안 조합·링크 생성은 서비스가 한다.
 */
@RestController
@RequestMapping("/api/unknowns")
@RequiredArgsConstructor
public class UnknownController {

    private final ProfileService profiles;
    private final CandidateFrameService frames;

    /**
     * "혹시 이 사람?" 제안. 엣지의 로컬 id 가 이미 등록된 사람에 묶여 있으면 서버가 그 사람으로 풀어 준다.
     * 삭제된 사람을 가리키는 제안(서버 id 로 직접, 또는 로컬 id 의 대상 감지가 삭제된 사람에 묶임)은 내보내지 않는다(suggestion null).
     *
     * @param profileId 풀렸으면 서버 프로필 id, 못 풀었으면 엣지 로컬 id 그대로 (= localId)
     * @param name      등록된 사람 이름. 아직 이름 없는 로컬 id(다른 후보)면 null
     * @param localId   엣지가 보낸 로컬 id (unknown-N) — 같은 카메라의 다른 후보를 찾을 때 쓴다. 엣지가 서버 프로필 id 로
     *                  직접 보냈으면 null
     * @param targetEventId 그 로컬 id 가 가리키는 감지 이벤트 id (서버 as-of 규칙 — 이름을 푸는 것과 같은 행). 이름이 없는 다른 후보를
     *                  고를 때 localId 대신 이것을 쓴다(엣지 재시작으로 같은 로컬 id 가 여러 사람에게 있을 수 있음). 직접 id·행 없음·자기 자신이면 null.
     *                  대상 행이 이 목록에 없을 수 있다(이미 이름이 붙음·limit 밖·감지 시각 + 5 s 여유 안의 나중 감지)
     *                  — 목록에서 찾아 있으면 함께 선택하고 없으면 버튼을 숨긴다
     */
    public record SuggestionView(String profileId, String name, String localId, float score, String targetEventId) {
    }

    /** @param snapshotUrl presigned URL. 스냅샷이 아직 업로드 전이거나 없으면 null */
    public record UnknownView(String eventId, String cameraId, String localId, Instant detectedAt,
                              String snapshotUrl, SuggestionView suggestion) {

        static UnknownView from(CandidateResult c) {
            CandidateResult.Suggestion s = c.suggestion();
            return new UnknownView(c.eventId(), c.cameraId(), c.localId(), c.detectedAt(), c.snapshotUrl(),
                    s == null ? null : new SuggestionView(s.profileId(), s.name(), s.localId(), s.score(),
                            s.targetEventId()));
        }
    }

    @GetMapping
    public List<UnknownView> list(Authentication auth, @RequestParam(defaultValue = "50") int limit) {
        return profiles.listCandidates(CurrentUser.id(auth), limit).stream().map(UnknownView::from).toList();
    }

    /**
     * 후보의 전체 장면(같은 사람이 찍힌 이벤트 대표 프레임 + 위치). 더블클릭할 때만 부르므로 목록 비용은 그대로.
     * 남의 후보·없음·지워진 후보·대표 프레임 없음은 404(구분 없음) — 화면은 기존 crop 을 보여 준다.
     */
    @GetMapping("/{eventId}/frame")
    public CandidateFrameService.CandidateFrame frame(Authentication auth, @PathVariable String eventId) {
        return frames.frame(CurrentUser.id(auth), eventId);
    }
}