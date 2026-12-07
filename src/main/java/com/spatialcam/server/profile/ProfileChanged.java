package com.spatialcam.server.profile;

/**
 * 프로필 변경 도메인 이벤트. {@link ProfileService} 가 트랜잭션 안에서 발행하고, 구독자(SSE)는 <b>커밋된 뒤에만</b> 받는다
 * (@TransactionalEventListener AFTER_COMMIT) — 롤백된 변경이 화면에 반영되는 유령 알림이 없다.
 *
 * @param version 이 변경이 먹은 카메라 version (엣지 동기화 기준값)
 */
public record ProfileChanged(String profileId, String cameraId, long version, Kind kind) {

    public enum Kind {
        REGISTERED, RENAMED, ATTACHED, DELETED,
        /**
         * 합쳐진 후보 하나가 그 사람에서 빠져 대표 벡터가 바뀌었다: 사용자가 뺐거나(R2 — 그 후보는 다시 후보 목록에 나온다), 합쳐진
         * 감지의 이벤트를 지웠다(DetectionRemoval — 후보 목록에는 돌아오지 않는다).
         */
        DETACHED,
        /** 대표 사진을 고르거나 자동으로 되돌렸다 — version 은 그대로(엣지·검색 문장과 무관). */
        SNAPSHOT
    }
}
