package com.spatialcam.server.unknown;

import java.util.List;
import java.util.Optional;

/**
 * unknowns 영속화 포트. 모든 쓰기는 단일 문장(auto-commit) — 반환 = 커밋 완료.
 */
public interface UnknownStore {

    /** @return true = 새로 기록(지운 사람의 감지 포함), false = 이미 있던 event_id (엣지 재전송) */
    default boolean insertIfAbsent(UnknownDetection detection) {
        return record(detection) != Recorded.DUPLICATE;
    }

    /** {@link #record} 결과. */
    enum Recorded {
        /** 새 후보 — 사진 업로드·알림 대상. */
        NEW,
        /**
         * 지운 사람의 늦게 온 감지(사용자 결정 12-03): 같은 camera·local_id 의 최신 감지(as-of 감지 시각)가 삭제된 프로필에 묶여 있다.
         * 행은 그 삭제된 프로필에 묶여 embedding 없이 snapshot_status = 'deleted' 로 남는다(V12 와 같은 모양) — 사진을 올리지 않고,
         * 후보 목록·피드에 나오지 않고, as-of 해석은 계속 "지운 사람" 을 가리킨다.
         */
        ERASED,
        /** 이미 있던 event_id (엣지 재전송) — 아무것도 바꾸지 않았다. */
        DUPLICATE
    }

    /**
     * 감지 1건 기록 — 지운 사람인지 판정과 기록이 한 문장이다(판정과 삽입 사이에 바뀌지 않게).
     */
    Recorded record(UnknownDetection detection);

    /**
     * 이 감지가 지운 사람의 것이면 그 (삭제된) 프로필 id — 이벤트를 저장하기 <b>전에</b> events.raw 에서 얼굴 데이터를 빼려고 쓴다.
     * 규칙은 {@link #record} 와 같다(LocalIdResolution.latestDetection, 기준 = 감지 시각).
     */
    Optional<String> erasedProfileFor(String cameraId, String localId, java.time.Instant detectedAt);

    /**
     * 그 감지의 events.raw 에서 얼굴 사진·Re-ID 벡터를 뺀다(DetectionEraser.scrub 와 같은 규칙, 멱등). 판정과 이벤트 저장 사이에
     * 프로필이 지워진 경쟁에서 {@link #record} 가 ERASED 를 돌려준 경우의 뒷정리.
     */
    void scrubRaw(String eventId);

    /** 스냅샷이 아직 오브젝트 스토리지에 없는 감지의 event_id (오래된 것부터). */
    List<String> findPendingSnapshots(int limit);

    /** 스냅샷 원본 = 그 감지의 events.raw (EventDTO 직렬화). 이벤트 행이 없으면 empty. */
    Optional<byte[]> loadRawEvent(String eventId);

    /**
     * pending 인 감지만 stored 로. @return false = pending 이 아니었다 — 이유는 {@link #snapshotStatus} 로 구분한다: 겹친 다른 실행이
     * 먼저 'stored' 로 끝냈으면 방금 올린 사진은 그대로 두고, 사람이 지워졌으면('deleted') 호출한 쪽이 지운다.
     */
    boolean markSnapshotStored(String eventId, String objectKey);

    /** 감지의 현재 snapshot_status. 감지 행이 없으면 empty. */
    Optional<String> snapshotStatus(String eventId);
    /** 엣지가 스냅샷을 비워 보냈거나 원본을 해석할 수 없음 — 더 시도하지 않는다. pending 인 감지만(지우기로 확정된 감지는 그대로). */
    void markSnapshotAbsent(String eventId);
    /**
     * 지우기로 확정된 감지에 방금 올라간 사진의 키를 남긴다 — 그 자리에서 지우지 못했을 때 삭제 sweep(DetectionEraser)이 지우게.
     * 이미 키가 있으면 그대로.
     */
    void keepSnapshotForPurge(String eventId, String objectKey);

    /** UnknownDetected 이벤트 행은 있는데 unknowns 행이 없는 것 (이 기능 이전에 수신된 이벤트). */
    List<byte[]> findUnindexedUnknownEvents(int limit);
}
