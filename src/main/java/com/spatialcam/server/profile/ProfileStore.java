package com.spatialcam.server.profile;

import java.time.Instant;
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

    /** 내 카메라의, 아직 이름이 없는 후보, 최근 감지부터. 이벤트를 지운 감지(사진 'deleted')는 빠진다. */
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

    /** profile_id 가 비어 있는 것만 연결(전에 빼낸 표시 detached_from 은 지운다). @return 연결된 행 수 */
    int assignUnknowns(Collection<String> eventIds, String profileId);

    /**
     * 프로필에 묶인 Unknown 들 (임베딩 포함, 최근 감지부터) — 대표 벡터·사진을 계산하는 재료. 이벤트를 지운 감지('deleted')는 뺀다:
     * 벡터를 남기던 버전(7b78a4e–b994f81)에서 지운 행이 평균에 계속 들어가지 않게. 합쳐진 후보 <b>목록</b>({@link #linkedCandidates})
     * 에는 사진 없는 항목으로 남는다.
     */
    List<UnknownCandidate> unknownsOf(String profileId);

    /**
     * 합쳐진 후보 하나를 프로필에서 뺀다(R2): profile_id = null, detached_from = 그 프로필. 이 프로필에 묶여 있을 때만.
     * 이벤트를 지운 감지('deleted', DetectionRemoval)면 Re-ID 벡터도 지운다 — 빼고 나면 후보 목록에 돌아오지 않는 숨은 행이 되어
     * 그 벡터를 지울 다른 경로가 없다(사람 삭제는 profile_id 기준). 지금의 감지 삭제는 벡터를 그때 바로 지우므로 이 조건은
     * 벡터를 남기던 버전(7b78a4e–b994f81)에서 지운 감지를 위한 것이다.
     * @return 바뀐 행 수 (0 또는 1)
     */
    int detachUnknown(String eventId, String profileId);

    /** 엣지가 이 프로필을 지웠다가 다시 만들어야 한다(동기화 Remove+Upsert 쌍, V19 rebuild_version). version 은 같은 변경의 것. */
    void markRebuild(String profileId, long version);

    void updateName(String profileId, String name, long version);

    /** 대표 벡터·사진을 바꾼다. snapshotEventId = 사용자가 고른 사진의 감지(유지할 때) 또는 null(자동). */
    void updateRepresentation(String profileId, float[] embedding, String snapshotKey, String snapshotEventId,
                              long version);

    /** 대표 사진 위의 원형 영역을 바꾼다(null = 지움). version 은 그대로. */
    void updateCrop(String profileId, SnapshotCrop crop);

    /** 지금 저장된 대표 임베딩(없으면 길이 0). */
    float[] storedEmbedding(String profileId);

    /** 대표 사진만 바꾼다(R2 (b)) — version 은 그대로: 사진은 동기화에 실리지 않고 검색 문장과도 무관하다. */
    void updateSnapshot(String profileId, String snapshotKey, String snapshotEventId);

    /** 프로필에 묶인 후보(임베딩 없이, 최근 감지부터) — 합쳐진 후보 사진 목록. */
    List<UnknownCandidate> linkedCandidates(String profileId);

    /** 내 카메라의 삭제되지 않은 프로필이면 camera_id (잠그지 않음 — 읽기 전용 조회용). */
    Optional<String> profileCamera(long ownerId, String profileId);

    /** tombstone: 이름·임베딩·썸네일(고른 사진 포함)을 지우고 deleted=true. 묶인 Unknown 의 임베딩도 지운다. */
    void markDeleted(String profileId, long version);

    // ------------------------------------------------------------------ 생체 정보 삭제 (V12, DetectionEraser)

    /** 프로필에 묶인 감지(UnknownDetected 이벤트)의 event_id. */
    List<String> linkedDetections(String profileId);

    /** 그 감지의 events.raw (EventDTO 직렬화). 행이 없으면 empty. */
    Optional<byte[]> rawEvent(String eventId);

    /** events.raw 를 바꾼다(얼굴 사진·Re-ID 벡터를 뺀 직렬화). */
    void replaceRaw(String eventId, byte[] raw);

    /**
     * 감지의 얼굴 사진을 지우기로 확정: snapshot_status = 'deleted', embedding = null. snapshot_key 는 스토리지 삭제 뒤에 지운다 —
     * 비어 있으면 업로드 키 규칙으로 채워 둔다(업로드 성공 뒤 키를 못 적은 고아 사진도 지워지게).
     */
    void markDetectionErased(String eventId);

    /** 삭제된 프로필에 묶였는데 아직 지우지 않은 감지(이 기능 이전에 삭제된 프로필, 또는 업로드와 겹친 경우). */
    List<String> detectionsToErase(int limit);

    /** 지우기로 확정했지만 스토리지에 사진이 남아 있을 수 있는 감지(snapshot_key 가 아직 있음). */
    List<ErasedSnapshot> snapshotsToPurge(int limit);

    /** 스토리지에서 지운 뒤 키를 비운다 — 그 사이 키가 바뀌었으면(다시 올라감) 건드리지 않는다. */
    void clearPurgedSnapshot(String eventId, String objectKey);

    record ErasedSnapshot(String eventId, String objectKey) {
    }

    Optional<Profile> findProfile(String profileId);

    /** 내 카메라들의 프로필. */
    List<Profile> listProfiles(long ownerId);

    /**
     * 후보 제안이 가리키는 프로필을 푼다 (엣지가 보낸 비교 대상 id → 서버 프로필). 피드의 사람 이름과 같은 규칙
     * ({@link LocalIdResolution}): direct(그 카메라의 서버 프로필 id, 삭제됐으면 이름 없이 + deleted) 또는 alias(후보 감지 시각
     * 이전의 최신 감지가 살아 있는 프로필에 묶인 로컬 id — 미할당·삭제면 풀지 않음, 삭제면 deleted).
     * 로컬 id 는 이름을 못 풀어도 그 감지 행이 있으면 결과에 있다(profileId null + targetEventId) — "아직 이름 없는 다른 후보와
     * 비슷함" 의 그 후보를 화면이 정확히 고르게.
     * 내 카메라의 ref 만 결과에 있다. 어느 쪽도 아니면 맵에 없다. 빈 컬렉션이면 조회 없이 빈 맵.
     */
    Map<SuggestionRef, SuggestionTarget> resolveSuggestions(long ownerId, Collection<SuggestionRef> refs);

    /**
     * 엣지가 후보와 함께 보낸 비교 대상 — 프로필·로컬 id 는 카메라별이라 카메라와 짝으로 다룬다.
     *
     * @param asOf 기준 시각 = 그 후보의 감지 시각 (엣지가 그때의 갤러리와 비교했다)
     */
    record SuggestionRef(String cameraId, String id, Instant asOf) {
    }

    /**
     * @param profileId     풀린 서버 프로필 id. 로컬 id 가 아직 사람에 안 묶였거나(미할당) 삭제된 사람에 묶였으면 null
     * @param name          등록 이름. 삭제된 프로필이거나 못 풀었으면 null
     * @param direct        true = 엣지가 서버 프로필 id 로 보냄, false = 로컬 id (풀렸든 아니든)
     * @param targetEventId 로컬 id 일 때 as-of 규칙이 고른 감지 행의 이벤트 id ({@link LocalIdResolution#latestDetection}).
     *                      direct 면 null
     * @param deleted       제안이 삭제된 사람을 가리킨다: direct 가 삭제된 프로필이거나, 로컬 id 의 as-of 감지 행이 삭제된
     *                      프로필에 묶여 있다(지워진 후보). 이름·대상 감지가 없는 것만으로는 구분할 수 없어 따로 싣는다
     */
    record SuggestionTarget(String profileId, String name, boolean direct, String targetEventId, boolean deleted) {
    }
}