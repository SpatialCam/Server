package com.spatialcam.server.auth;

import java.util.Optional;

/**
 * 비밀번호 찾기에 필요한 기기 자격 증명 조회 — auth 가 정의하고 camera 패키지의 저장소가 구현하는 포트.
 *
 * <p>왜 포트인가: 계정 복구는 계정(auth) 업무지만 증거는 카메라의 기기 비밀번호다. auth 가 camera 서비스를 직접
 * 부르면 camera → auth(UserStore) 와 합쳐 패키지 순환이 생긴다. auth 는 "주인 있는 카메라의 비밀번호 해시와 주인 아이디"
 * 라는 최소한의 질문만 정의하고, 답은 camera 쪽이 준다 (의존 방향: camera → auth 한 방향).
 */
public interface CameraCredentials {

    /** 주인이 있는 카메라만. 없는 카메라·주인 없는 카메라는 empty (호출자는 둘을 구분하지 않는다). */
    Optional<ClaimedCamera> findClaimed(String cameraId);

    /** @param secretHash 기기 비밀번호 해시 ({bcrypt}…) */
    record ClaimedCamera(String cameraId, String secretHash, String ownerUsername) {
    }
}
