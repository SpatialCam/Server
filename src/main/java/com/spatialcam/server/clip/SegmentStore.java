package com.spatialcam.server.clip;

/** 연속 녹화 조각 저장(V21). */
public interface SegmentStore {

    /**
     * 조각 행 + 적힌 체류를 한 트랜잭션으로 넣거나 덮어쓴다(같은 키 재전송 = 마지막 헤더가 정답, 멱등).
     *
     * @return true = 최초 수신, false = 재전송
     */
    boolean upsert(SegmentRecord segment);

    /**
     * (카메라, run) 단위 트랜잭션 잠금(pg_advisory_xact_lock) — 수신(오브젝트 put + 행 upsert)과 GC(판정 + 삭제)가 같은 run 에서
     * 엇갈리지 않게. 트랜잭션 안에서 부를 것(트랜잭션 끝에 풀린다).
     */
    void lockRun(String cameraId, String runId);

    /** {@link #lockRun} 의 잠금 키 — GC 도 같은 식을 쓴다. */
    static String lockKey(String cameraId, String runId) {
        return "segment-run:" + cameraId + "/" + runId;
    }
}
