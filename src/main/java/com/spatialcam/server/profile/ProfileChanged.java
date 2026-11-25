package com.spatialcam.server.profile;

/**
 * 프로필 변경 도메인 이벤트. {@link ProfileService} 가 트랜잭션 안에서 발행하고, 구독자(SSE)는 <b>커밋된 뒤에만</b> 받는다
 * (@TransactionalEventListener AFTER_COMMIT) — 롤백된 변경이 화면에 반영되는 유령 알림이 없다.
 *
 * @param version 이 변경이 먹은 카메라 version (엣지 동기화 기준값)
 */
public record ProfileChanged(String profileId, String cameraId, long version, Kind kind) {

    public enum Kind {
        REGISTERED, RENAMED, ATTACHED, DELETED
    }
}
