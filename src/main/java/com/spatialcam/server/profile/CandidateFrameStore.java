package com.spatialcam.server.profile;

import java.time.Instant;
import java.util.Optional;

/**
 * 후보(사람 첫 감지)의 "전체 장면" 조회 포트 (읽기 전용). 후보 화면에서 crop 만으로 누군지 모를 때, 같은 사람이 찍힌 이벤트의
 * 대표 프레임(클립 헤더의 keyframe, 이미 저장된 것)을 가리킨다 — 새로 저장하는 얼굴 데이터는 없다.
 */
public interface CandidateFrameStore {

    /** 같은 track 으로 찾을 때의 시간 창(±초). track_id 는 엣지 프로세스가 재시작하면 처음부터 다시 센다. */
    int TRACK_WINDOW_SECONDS = 30;

    /**
     * 그 후보와 같은 사람이 나온, 대표 프레임이 있는 이벤트 하나. 고르는 순서:
     * <ol>
     *   <li>{@link Match#TRACK}: 같은 카메라·같은 track_id 의 사람 참여 행(주체든 동반 대상이든), 감지 시각 ±{@value #TRACK_WINDOW_SECONDS}초,
     *       그중 감지 시각에 가장 가까운 것.</li>
     *   <li>{@link Match#LOCAL_ID}: 없으면 그 로컬 id 가 실린 사람 참여 행 중 as-of 규칙({@link LocalIdResolution#latestDetection})이
     *       바로 이 감지를 가리키는 것(번호 재사용 뒤의 다른 사람은 빠진다), 감지 시각에 가장 가까운 것.</li>
     * </ol>
     * 두 사진 시각의 차(대표 프레임 − 후보 사진)가 상한(기본 10 s, spatialcam.profile.candidate-frame-max-offset-ms)을 넘는 이벤트는
     * 처음부터 후보가 아니다 — 다른 순간의 장면을 같은 사람의 장면으로 보여 주지 않게(12-04 사용자 결정, 구현 주석 참고).
     * 내 카메라의 후보가 아니거나, 얼굴 데이터가 지워진 후보(snapshot_status 'deleted' — 프로필 삭제), 삭제된 프로필에 묶인 후보면
     * empty (호출자가 구분 없이 404).
     */
    Optional<Frame> find(long ownerId, String unknownEventId);

    enum Match { TRACK, LOCAL_ID }

    /**
     * @param sourceEventId 대표 프레임을 가진 이벤트
     * @param keyframeKey   그 대표 프레임의 저장소 key
     * @param sourceAt      그 대표 프레임이 찍힌 시각 = 그 이벤트의 판정 시각(events.judged_wall_ms), 모르면(구 엣지) 발생 시각
     * @param detectedAt    후보 사진이 찍힌 시각 = 후보 이벤트의 판정 시각(UnknownDetected 의 snapshot 시점), 모르면 감지 시각
     * @param box           그 사람의 원본 프레임 px {x, y, w, h} — 없으면 null
     * @param frameWidth    원본 프레임 너비(모르면 0)
     * @param frameHeight   원본 프레임 높이(모르면 0)
     */
    record Frame(String sourceEventId, String keyframeKey, Instant sourceAt, Instant detectedAt, int[] box,
                 int frameWidth, int frameHeight, Match match) {
    }
}
