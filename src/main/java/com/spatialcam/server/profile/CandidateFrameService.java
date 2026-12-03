package com.spatialcam.server.profile;

import java.time.Duration;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.spatialcam.server.common.NotFoundException;
import com.spatialcam.server.storage.ObjectStorage;
import com.spatialcam.server.storage.ObjectStorageException;

/**
 * 후보 화면의 "전체 장면" 팝업: 그 후보와 같은 사람이 찍힌 이벤트 대표 프레임 링크 + 그 사람 위치(0–1 정규화).
 *
 * <p>새로 저장하는 얼굴 데이터는 없다 — 이미 있는 이벤트 대표 프레임(사건 기록)을 가리킬 뿐이다. 프로필을 지우면 그 후보의 감지는
 * 'deleted' 가 되어 이 조회가 404 다(대표 프레임 자체는 사건 기록으로 남는다 — 12-03 보고서 문구). 링크는 피드와 같은 로컬 서명
 * presigned URL(시간 제한).
 */
@Service
@RequiredArgsConstructor
public class CandidateFrameService {

    static final int MAX_EVENT_ID_LENGTH = 128;

    private final CandidateFrameStore store;
    private final ObjectStorage storage;

    /**
     * @throws NotFoundException 내 카메라의 후보가 아님 · 지워진 후보 · 같은 사람의 대표 프레임 없음 (→ 404, 구분 없음)
     */
    @Transactional(readOnly = true)
    public CandidateFrame frame(long ownerId, String unknownEventId) {
        if (unknownEventId == null || unknownEventId.isBlank() || unknownEventId.length() > MAX_EVENT_ID_LENGTH) {
            throw new NotFoundException("candidate frame not found");
        }
        CandidateFrameStore.Frame f = store.find(ownerId, unknownEventId)
                .orElseThrow(() -> new NotFoundException("candidate frame not found"));
        return new CandidateFrame(link(f.keyframeKey()), f.sourceEventId(),
                Duration.between(f.detectedAt(), f.sourceAt()).toMillis() / 1000.0,
                normalized(f.box(), f.frameWidth(), f.frameHeight()),
                f.match() == CandidateFrameStore.Match.TRACK ? "track" : "local-id");
    }

    /**
     * 원본 프레임 px → 0–1. 대표 프레임은 원본의 비율 유지 축소라(엣지 클립 인코더) 정규화 좌표가 그대로 맞는다 — 픽셀 환산은
     * 화면이 이미지 실제 크기로 한다(서버가 이미지를 열지 않게). 프레임 크기를 모르거나 box 가 없으면 null(화면은 박스 없이 보여 준다).
     */
    static Box normalized(int[] box, int frameW, int frameH) {
        if (box == null || box.length != 4 || frameW <= 0 || frameH <= 0 || box[2] <= 0 || box[3] <= 0) {
            return null;
        }
        double x0 = clamp((double) box[0] / frameW);
        double y0 = clamp((double) box[1] / frameH);
        double x1 = clamp((box[0] + (double) box[2]) / frameW);
        double y1 = clamp((box[1] + (double) box[3]) / frameH);
        if (x1 <= x0 || y1 <= y0) {
            return null;
        }
        return new Box(round(x0), round(y0), round(x1 - x0), round(y1 - y0));
    }

    private static double clamp(double v) {
        return Math.max(0, Math.min(1, v));
    }

    /** 소수 4자리(1080p 에서도 0.2 px 미만) — 부동소수 잡음(0.19999999999999998)이 응답에 나가지 않게. */
    private static double round(double v) {
        return Math.round(v * 10_000) / 10_000.0;
    }

    /** 서명 실패면 null — 화면은 기존 crop 만 보여 준다(피드의 링크 규칙과 같다). */
    private String link(String key) {
        try {
            return storage.downloadUrl(key);
        } catch (ObjectStorageException e) {
            return null;
        }
    }

    /**
     * @param keyframeUrl   대표 프레임 presigned URL. 서명 실패면 null
     * @param sourceEventId 그 대표 프레임의 이벤트
     * @param offsetSec     그 이벤트의 발생 시각(events.wall_time) − 감지 시각(초, 음수 = 감지 전). <b>사진이 찍힌 시각이 아니다</b>:
     *                      엣지 a95b75a 부터 발생 시각은 판정보다 앞당겨 찍히고(Loitering STARTED 3.5 s, Fall 2.0 s, Transit
     *                      1.5 s — 엣지 EVENT_LEAD_*_SEC 설정값) 대표 프레임은 판정 프레임이라, 사진은 이 값보다 최대 그만큼 뒤다.
     *                      서버는 판정 시각을 받지 않는다(clips.event_time = 같은 발생 시각). 화면은 대략값으로만 쓰거나 보이지 않는다
     * @param box           그 사람 위치(대표 프레임 기준 0–1). 모르면 null
     * @param match         "track"(같은 track) | "local-id"(as-of 로 같은 로컬 id)
     */
    public record CandidateFrame(String keyframeUrl, String sourceEventId, double offsetSec, Box box, String match) {
    }

    public record Box(double x, double y, double w, double h) {
    }
}
