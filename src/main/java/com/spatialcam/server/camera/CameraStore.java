package com.spatialcam.server.camera;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * 카메라 영속화 포트. 쓰기 메서드는 {@link CameraService} 의 트랜잭션 안에서 실행된다는 전제.
 */
public interface CameraStore {

    /** 출고 결과. */
    enum Provision { CREATED, DUPLICATE, OVERLAPS }

    /**
     * 출고(행 생성). 같은 id 가 있으면 DUPLICATE, 기존 id 와 '-' 경계 접두어 관계면(새 id 가 "기존-…" 이거나 기존 id 가 "새-…")
     * OVERLAPS — 둘 다 만들지 않는다. 엣지 event_id 는 "&lt;camera_id&gt;-…" 이고 서버는 그 접두어로 기기를 가른다
     * ({@code DeviceContext.checkEventId}) → cam-1 과 cam-1-2 가 함께 있으면 cam-1 기기가 "cam-1-2-…" id 를 통과시킨다.
     * 비교는 대소문자 구분(camera_id PK·접두어 검사와 같다). 동시 출고끼리도 겹치지 않게 직렬화한다(구현 주석).
     */
    Provision provision(String cameraId, String secretHash);

    /** 이미 저장된 겹치는 쌍(앞 = 짧은 id) — 이 검사 이전에 출고된 행. 기동 시 경고용, 최대 limit 쌍. */
    List<String[]> overlappingPairs(int limit);

    /** 행을 잠그고(SELECT … FOR UPDATE, 커밋까지) 읽는다 — claim 의 "확인 → 주인 지정" 사이에 끼어들 수 없게. */
    Optional<CameraRow> lockForClaim(String cameraId);

    void assignOwner(String cameraId, long ownerId, Instant claimedAt);

    /** 카메라 주인의 users.id. 없는 카메라·주인 없는 카메라는 empty. */
    Optional<Long> ownerOf(String cameraId);

    /** 그 사용자의 카메라, 등록 순. */
    List<Camera> listByOwner(long ownerId);

    /**
     * @param ownerId    null = 주인 없음
     * @param lastSeenAt 기기가 마지막으로 gRPC 인증에 성공한 시각(V11). null = 한 번도 안 옴
     */
    record CameraRow(String cameraId, String secretHash, Long ownerId, Instant claimedAt, Instant lastSeenAt) {
    }

    /** @param lastSeenAt null = 한 번도 안 옴 */
    record Camera(String cameraId, Instant claimedAt, Instant lastSeenAt) {
    }
}
