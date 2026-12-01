package com.spatialcam.server.unknown;

import java.util.List;
import java.util.Optional;

/**
 * unknowns 영속화 포트. 모든 쓰기는 단일 문장(auto-commit) — 반환 = 커밋 완료.
 */
public interface UnknownStore {

    /** @return true = 새로 기록, false = 이미 있던 event_id (엣지 재전송) */
    boolean insertIfAbsent(UnknownDetection detection);

    /** 스냅샷이 아직 오브젝트 스토리지에 없는 감지의 event_id (오래된 것부터). */
    List<String> findPendingSnapshots(int limit);

    /** 스냅샷 원본 = 그 감지의 events.raw (EventDTO 직렬화). 이벤트 행이 없으면 empty. */
    Optional<byte[]> loadRawEvent(String eventId);

    /**
     * pending 인 감지만 stored 로. @return false = 그 사이 상태가 바뀜(사람이 지워져 'deleted') — 방금 올린 사진은 호출한 쪽이 지운다.
     */
    boolean markSnapshotStored(String eventId, String objectKey);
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
