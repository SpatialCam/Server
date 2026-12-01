package com.spatialcam.server.camera;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * 카메라 영속화 포트. 쓰기 메서드는 {@link CameraService} 의 트랜잭션 안에서 실행된다는 전제.
 */
public interface CameraStore {

    /** @return true = 생성, false = 같은 camera_id 가 이미 있음 */
    boolean insertIfAbsent(String cameraId, String secretHash);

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
