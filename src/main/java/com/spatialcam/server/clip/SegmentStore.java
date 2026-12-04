package com.spatialcam.server.clip;

/** 연속 녹화 조각 저장(V21). */
public interface SegmentStore {

    /**
     * 조각 행 + 적힌 체류를 한 트랜잭션으로 넣거나 덮어쓴다(같은 키 재전송 = 마지막 헤더가 정답, 멱등).
     *
     * @return true = 최초 수신, false = 재전송
     */
    boolean upsert(SegmentRecord segment);
}
