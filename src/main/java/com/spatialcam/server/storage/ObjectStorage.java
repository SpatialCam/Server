package com.spatialcam.server.storage;

import java.nio.file.Path;
import java.util.Optional;

/**
 * 오브젝트 스토리지 포트. 클립 코드는 S3 SDK 를 모른다.
 *
 * <p>같은 key 로 다시 put 하면 덮어쓴다 — 엣지 재전송을 멱등하게 만드는 성질.
 *
 * @throws ObjectStorageException 스토리지가 지금 요청을 받지 못함 (→ UNAVAILABLE, 엣지 재시도)
 */
public interface ObjectStorage {

    void put(String key, Path file, String contentType);

    void put(String key, byte[] bytes, String contentType);

    /**
     *  브라우저가 서버를 거치지 않고 직접 내려받을 수 있는 시간 제한 URL (presigned GET)
     *  로컬 서명 계산이라 스토리지에 접속하지 않고, 스토리지 장애와 무관하게 만들어짐
     *  영상 seek에 필요한 HTTP Range 요청도 스토리지가 그대로 처리
     *
     *  @throws ObjectStorageException 서명용 자격 증명을 얻지 못함(AWS 인스턴스 역할 없음·IMDS 에 닿지 않음) — 목록을 만드는 쪽은
     *                                 그 링크만 비운다
     */
    String downloadUrl(String key);

    /**
     * 오브젝트 바이트 전체(대표 프레임처럼 작은 것 — RAG 이미지 벡터, 6-2).
     *
     * @return 없는 key 면 empty — 다시 해도 같은 결과(그 오브젝트 고유 문제)
     * @throws ObjectStorageException 스토리지가 지금 요청을 받지 못함 (일시 장애 — 호출한 쪽이 나중에 다시). 버킷이 없는 것도
     *                                여기 — 오브젝트 하나가 아니라 설정·볼륨 문제라 모든 읽기가 같이 실패한다
     */
    Optional<byte[]> read(String key);

    /**
     * 오브젝트 삭제. 없는 key 도 성공(멱등) — 재시도가 안전하다.
     *
     * @throws ObjectStorageException 스토리지가 지금 요청을 받지 못함 (호출한 쪽이 나중에 다시)
     */
    void delete(String key);

    /**
     * 오브젝트의 바이트 구간 [first, last] 을 흘려 읽는다(연속 녹화 조각 프록시 — HLS Range 요청). 부른 쪽이 닫는다.
     * 구간은 부른 쪽이 오브젝트 크기 안으로 맞춘다(조각 행의 total_bytes).
     *
     * @return 없는 key 면 empty
     * @throws ObjectStorageException 스토리지가 지금 요청을 받지 못함
     */
    default Optional<java.io.InputStream> openRange(String key, long first, long last) {
        throw new UnsupportedOperationException("ranged read is not supported by " + getClass().getSimpleName());
    }

    /** 이 접두어 아래 오브젝트를 모두 지운다(조각 GC — 재전송으로 확장자가 바뀐 옛 오브젝트까지). 멱등. */
    default void deletePrefix(String prefix) {
        throw new UnsupportedOperationException("prefix delete is not supported by " + getClass().getSimpleName());
    }
}