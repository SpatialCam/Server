package com.spatialcam.server.storage;

import java.nio.file.Path;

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
}