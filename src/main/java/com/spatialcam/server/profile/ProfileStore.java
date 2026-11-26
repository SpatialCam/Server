package com.spatialcam.server.profile;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 프로필 영속화 포트. unknowns 의 프로필 연결(profile_id 컬럼)도 여기서 다룬다.
 *
 * <p>쓰기 메서드는 호출자의 트랜잭션 안에서 실행된다는 전제 — {@link ProfileService} 가 경계를 잡는다.
 * "lock..." 은 행 잠금(SELECT … FOR UPDATE)을 커밋까지 쥔다.
 *
 * <p><b>ownerId 를 받는 메서드는 그 사용자가 소유한 카메라(cameras.owner_id)의 행만 다룬다</b> — 남의 행은 "없는 행" 과
 * 같다(호출자는 404 로 바꾼다). 요청자가 고른 id 로 시작하는 진입점(목록·잠금·이름 조회)만 거르면 충분하다: 나머지
 * 메서드는 이 진입점을 통과한 id 에만 쓰인다. 카메라 소유는 한 번 정해지면 바뀌지 않으므로(해제 기능 없음) cameras 행은
 * 잠그지 않는다 — 해제를 만들면 여기서 소유 행도 잠가야 한다.
 */
public interface ProfileStore {

    /** 내 카메라의, 아직 이름이 없는 후보, 최근 감지부터. */
    List<UnknownCandidate> listUnassignedUnknowns(long ownerId, int limit);

    /**
     * 해당 Unknown 들 중 내 카메라의 것을 잠그고 읽는다(임베딩 포함). 없는 id·남의 id 는 결과에서 빠진다.
     * 구현은 행을 항상 같은 순서(event_id 순)로 잠가야 한다 — 겹치는 집합을 동시에 잠그는 요청끼리 교착하지 않도록.
     */
    List<UnknownCandidate> lockUnknowns(long ownerId, Collection<String> eventIds);

    /** 내 카메라의 삭제되지 않은 프로필을 잠그고 camera_id 를 돌려준다. 남의 프로필은 empty. */
    Optional<String> lockProfileCamera(long ownerId, String profileId);

    /** 카메라의 다음 version. 카운터 행 잠금이 커밋까지 유지돼 같은 카메라 변경을 직렬화한다. */
    long nextVersion(String cameraId);

    void insertProfile(String profileId, String cameraId, String name,
                       float[] embedding, String snapshotKey, long version);

    /** profile_id 가 비어 있는 것만 연결. @return 연결된 행 수 */
    int assignUnknowns(Collection<String> eventIds, String profileId);

    /** 프로필에 묶인 Unknown 들 (임베딩 포함, 최근 감지부터). */
    List<UnknownCandidate> unknownsOf(String profileId);

    void updateName(String profileId, String name, long version);

    void updateRepresentation(String profileId, float[] embedding, String snapshotKey, long version);

    /** tombstone: 이름·임베딩·썸네일을 지우고 deleted=true. 묶인 Unknown 의 임베딩도 지운다. */
    void markDeleted(String profileId, long version);

    Optional<Profile> findProfile(String profileId);

    /** 내 카메라들의 프로필. */
    List<Profile> listProfiles(long ownerId);

    /**
     * 후보 제안이 가리키는 프로필을 푼다 (엣지가 보낸 비교 대상 id → 서버 프로필). 피드의 사람 이름과 같은 규칙
     * ({@code JdbcEventFeedStore}):
     * <ol>
     *   <li>direct — 그 카메라의 서버 프로필 id (5단계 동기화 이후 엣지가 서버 id 로 보낼 때). 삭제된 프로필이면 이름 없이.</li>
     *   <li>alias — 카메라 로컬 id(unknown-N)의 <b>가장 최근 감지</b>가 살아 있는 프로필에 묶인 경우. 최근 감지가
     *       미할당이거나 삭제된 프로필이면 풀지 않는다(번호 재사용 시 예전 사람으로 되돌아가지 않게).</li>
     * </ol>
     * 내 카메라의 ref 만 결과에 있다. 어느 쪽도 아니면 맵에 없다. 빈 컬렉션이면 조회 없이 빈 맵.
     */
    Map<SuggestionRef, SuggestionTarget> resolveSuggestions(long ownerId, Collection<SuggestionRef> refs);

    /** 엣지가 후보와 함께 보낸 비교 대상 — 프로필·로컬 id 는 카메라별이라 카메라와 짝으로 다룬다. */
    record SuggestionRef(String cameraId, String id) {
    }

    /**
     * @param name   등록 이름. 삭제된 프로필이면 null
     * @param direct true = 엣지가 서버 프로필 id 로 보냄, false = 로컬 id 를 묶인 프로필로 풀었음
     */
    record SuggestionTarget(String profileId, String name, boolean direct) {
    }
}