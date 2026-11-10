package com.spatialcam.server.storage;

/**
 * 오브젝트 스토리지가 요청을 처리하지 못함. 정의상 <b>일시 장애</b>로 취급한다(→ UNAVAILABLE).
 *
 * <p>네트워크·타임아웃·5xx 뿐 아니라 권한 오류·버킷 없음 같은 설정 문제도 여기로 온다.
 * 설정 문제는 모든 클립에 똑같이 실패하므로, 영구 실패로 분류하면 엣지가 클립을 <i>전부</i>
 * dead-letter 로 보낸다. 일시 장애로 두면 엣지 spool 에 보관된 채 설정을 고친 뒤 자동으로 올라온다.
 */
public class ObjectStorageException extends RuntimeException {

    public ObjectStorageException(String message, Throwable cause) {
        super(message, cause);
    }
}