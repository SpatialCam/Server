package com.spatialcam.server.profile;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 프로필 영속화 포트. unknowns 의 프로필 연결(profile_id 컬럼)도 여기서 다룬다.
 *
 * <p>쓰기 메서드는 호출자의 트랜잭션 안에서 실행된다는 전제 — {@link ProfileService} 가 경계를 잡는다.
 * "...ForUpdate" 는 행 잠금(SELECT … FOR UPDATE)을 커밋까지 쥔다.
 */
public interface ProfileStore {

    /** 아직 이름이 없는 후보, 최근 감지부터 */
    List<UnknownCandidate> listUnassignedUnknowns(int limit);


    /** 해당 Unknown 들을 잠그고 읽음 (embedding 포함). 없는 id는 결과에서 빠짐 */
    List<UnknownCandidate> lockUnknowns(Collection<String> eventIds);

    /** 삭제되지 않은 프로필을 잠그고 camera_id를 돌려줌 */
    Optional<String> lockProfileCamera(String profileId);

    /** 카메라의 다음 version. 카운터 행 잠금이 커밋까지 유지돼 가튼 카메라 변경을 직렬화 */
    long nextVersion(String cameraId);

    void insertProfile(String profileId, String cameraId, String name, float[] embedding, String snapshotKey, long verison);

    /** profile_id가 비어 있는 것만 연결 */
    int assignUnknowns(Collection<String> eventIds, String profileId);

    /** 프로필에 묶인 Unknown들 */
    List<UnknownCandidate> unknownsOf(String profileId);

    void updateName(String profileId, String name, long version);

    void updateRepresentation(String profileId, float[] embedding, String snapshotKey, long version);

    /** tombstone: 이름, 임베딩, 썸네일을 지우고 delete=true. 묶인 Unknown의 임베딛도 지움 */
    void markDeleted(String profileId, long version);

    Optional<Profile> findProfile(String profileId);

    List<Profile> listProfiles();

    /** 삭제되지 않은 프로필의 이름 */
    Map<String, String> namesOf(Collection<String> profileIds);
}
