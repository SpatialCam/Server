package com.spatialcam.server.device;

import java.time.Duration;
import java.time.Instant;
import java.util.Optional;

/**
 * 엣지 기기 인증이 cameras 테이블에서 필요로 하는 것만 담은 포트(구현: camera 패키지의 JdbcCameraStore).
 * 사람 계정·주인 정보는 들어 있지 않다 — 기기 인증 경로가 사용자 데이터를 읽을 길을 만들지 않는다.
 */
public interface DeviceCredentialStore {

    /** 출고된 카메라의 기기 비밀번호 해시({bcrypt}…). 없는 카메라는 empty. 주인 유무와 무관(claim 전 카메라도 인증된다). */
    Optional<String> secretHash(String cameraId);

    /**
     * 마지막 연결 시각을 기록한다 — 이미 기록된 값이 minInterval 보다 최근이면 쓰지 않는다(조건부 UPDATE).
     *
     * @return true = 이번에 썼다
     */
    boolean touchLastSeen(String cameraId, Instant now, Duration minInterval);
}
