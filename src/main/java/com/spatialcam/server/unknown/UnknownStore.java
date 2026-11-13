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

    void markSnapshotStored(String eventId, String objectKey);

    /** 엣지가 스냅샷을 비워 보냈거나 원본을 해석할 수 없음 — 더 시도하지 않는다. */
    void markSnapshotAbsent(String eventId);

    /** UnknownDetected 이벤트 행은 있는데 unknowns 행이 없는 것 (이 기능 이전에 수신된 이벤트). */
    List<byte[]> findUnindexedUnknownEvents(int limit);
}
