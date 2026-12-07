package com.spatialcam.server.profile;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.spatialcam.server.common.ConflictException;
import com.spatialcam.server.common.InvalidRequestException;
import com.spatialcam.server.common.TextNormalizer;
import com.spatialcam.server.common.NotFoundException;
import com.spatialcam.server.event.EventTagService;
import com.spatialcam.server.storage.ObjectStorage;
import com.spatialcam.server.storage.ObjectStorageException;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * 프로필 업무 계층 (REQ-02 "사용자가 이름 입력"). 컨트롤러는 이 클래스만 안다 — 저장소(ProfileStore)와
 * 오브젝트 스토리지(ObjectStorage)는 이 아래에 숨는다.
 *
 * <p>모든 변경은 version 을 하나 먹는다 → 5단계 엣지 동기화의 원본.
 *
 * <p><b>여기는 트랜잭션을 쓴다</b> (gRPC 수신은 단일 문장 auto-commit 이었다): 등록 하나가
 * 프로필 생성 + Unknown 연결 + version 증가라는 여러 행 변경이고, 일부만 반영되면 안 되기 때문이다.
 * 컨트롤러는 이 메서드가 반환한(= 커밋된) 뒤에 응답한다.
 *
 * <p>잠금 순서: 프로필 → Unknown(event_id 순) → 카메라 version 카운터. 남이 쥐고 있을 수 있는 잠금
 * (프로필·Unknown)은 항상 카운터보다 먼저 잡는다. 예외 하나 — {@link #delete} 는 카운터 뒤에 자기 프로필에
 * 묶인 Unknown 을 갱신한다. 그 행에 닿는 다른 경로는 (1) attach: 같은 프로필 잠금에서 먼저 막히고,
 * (2) register/attach(다른 프로필): 잠근 뒤 409 로 끝나 카운터를 요청하지 않는다. 따라서 대기 사이클이 없다.
 *
 * <p><b>소유 범위 (4d-1c)</b>: 모든 공개 메서드는 요청자 id(ownerId)를 받고, 그 사용자가 소유한 카메라의 데이터만 다룬다.
 * 남의 후보·프로필은 "없는 것" 과 같아서 404 — 403 을 주면 그 id 가 존재한다는 사실이 새어 나간다. 소유 확인은 저장소의
 * 잠금 쿼리 안에서(같은 문장) 이뤄지므로 "확인 후 사용" 사이에 끼어들 틈이 없다.
 *
 * <p>로그에는 이름을 남기지 않는다 — 삭제(tombstone)가 DB 에서 이름을 지워도 로그 파일에는 남기 때문.
 * 추적은 profileId 로 한다.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ProfileService {

    static final int MAX_NAME_LENGTH = 50;
    static final int MAX_UNKNOWNS_PER_REQUEST = 50;
    static final int MAX_CANDIDATE_LIMIT = 200;

    /** 409 의 뜻(ProblemDetail type urn:spatialcam:problem:…) — 대시보드가 문구를 나눠 보인다. */
    static final String LAST_CANDIDATE = "last-candidate";
    static final String INVALID_VECTOR = "invalid-vector";
    static final String SNAPSHOT_UNAVAILABLE = "snapshot-unavailable";

    private final ProfileStore store;
    private final ObjectStorage storage;
    /** 변경 알림. 트랜잭션 안에서 발행하고 구독자는 커밋 후에 받는다 — 서비스는 SSE(web)를 모른다. */
    private final ApplicationEventPublisher events;
    /** 삭제 시 묶인 감지의 얼굴 사진·Re-ID 벡터를 같은 트랜잭션에서 지운다(스토리지 객체는 커밋 뒤). */
    private final DetectionEraser eraser;
    /** 삭제 시 이름이 든 직접 고친 설명을 되돌린다(같은 트랜잭션). */
    private final EventTagService tags;

    // ------------------------------------------------------------------ 조회

    /** 아직 이름이 없는 후보, 최근 감지부터. limit 은 1..MAX_CANDIDATE_LIMIT 로 자른다. */
    @Transactional(readOnly = true)
    public List<CandidateResult> listCandidates(long ownerId, int limit) {
        int bounded = Math.max(1, Math.min(limit, MAX_CANDIDATE_LIMIT));   // Math.clamp 는 Java 21 — toolchain 17
        List<UnknownCandidate> unknowns = store.listUnassignedUnknowns(ownerId, bounded);
        // 제안 대상을 한 번에 푼다 (행마다 조회하는 N+1 회피). 내 카메라 범위에서만.
        Map<ProfileStore.SuggestionRef, ProfileStore.SuggestionTarget> targets = store.resolveSuggestions(ownerId,
                unknowns.stream().filter(ProfileService::hasSuggestion).map(ProfileService::suggestionRef)
                        .distinct().toList());
        return unknowns.stream().map(u -> toCandidateResult(u, targets)).toList();
    }

    @Transactional(readOnly = true)
    public List<ProfileResult> list(long ownerId) {
        return store.listProfiles(ownerId).stream().map(this::toProfileResult).toList();
    }

    /**
     * 이 사람에 합쳐진 후보들(사진 보기 화면, R2): 최근 감지부터, 사진 링크와 지금 대표 사진인지. 남의·없는·지워진 사람은 404.
     * 사진이 없는 후보(업로드 전·없음)도 목록에는 있다(링크 null) — 빼기는 할 수 있다.
     */
    @Transactional(readOnly = true)
    public List<LinkedCandidateResult> listLinked(long ownerId, String profileId) {
        store.profileCamera(ownerId, profileId)
                .orElseThrow(() -> new NotFoundException("profile not found: " + profileId));
        String representative = store.findProfile(profileId).map(Profile::snapshotKey).orElse(null);
        return store.linkedCandidates(profileId).stream()
                .map(u -> new LinkedCandidateResult(u.eventId(), u.localId(), u.detectedAt(), linkOf(u.snapshotKey()),
                        u.snapshotKey() != null && u.snapshotKey().equals(representative)))
                .toList();
    }

    /**
     * @param representative 지금 이 사람의 대표 사진(고른 것 또는 자동)이 이 후보의 사진이다
     */
    public record LinkedCandidateResult(String eventId, String localId, java.time.Instant detectedAt,
                                        String snapshotUrl, boolean representative) {
    }

    // ------------------------------------------------------------------ 변경

    /**
     * 이름 등록. 트랙 파편화로 한 사람이 여러 Unknown(unknown-3, unknown-7 …)으로 갈라졌으면 한 번에 묶는다.
     */
    @Transactional
    public ProfileResult register(long ownerId, String name, List<String> unknownEventIds) {
        String cleanName = validName(name);
        Set<String> ids = validIds(unknownEventIds);

        List<UnknownCandidate> unknowns = lockAvailableUnknowns(ownerId, ids);
        Set<String> cameras = unknowns.stream().map(UnknownCandidate::cameraId).collect(Collectors.toSet());
        if (cameras.size() > 1) {
            // 프로필은 엣지 갤러리 하나에 속한다 (동기화가 camera_id 단위)
            throw new InvalidRequestException("unknowns from different cameras cannot be merged: " + cameras);
        }
        String cameraId = cameras.iterator().next();

        long version = store.nextVersion(cameraId);
        String profileId = "p-" + UUID.randomUUID();
        store.insertProfile(profileId, cameraId, cleanName,
                Embeddings.meanDirection(unknowns), latestSnapshot(unknowns), version);
        assign(ids, profileId);

        log.info("profile registered id={} camera={} from {} unknown(s) v{}",
                profileId, cameraId, ids.size(), version);
        events.publishEvent(new ProfileChanged(profileId, cameraId, version, ProfileChanged.Kind.REGISTERED));
        return reload(profileId);
    }

    /** 이미 등록된 사람이 새 Unknown 으로 다시 잡힌 경우(엣지 갤러리 초기화 등) 기존 프로필에 붙인다. */
    @Transactional
    public ProfileResult attach(long ownerId, String profileId, List<String> unknownEventIds) {
        Set<String> ids = validIds(unknownEventIds);
        String cameraId = store.lockProfileCamera(ownerId, profileId)
                .orElseThrow(() -> new NotFoundException("profile not found: " + profileId));

        List<UnknownCandidate> unknowns = lockAvailableUnknowns(ownerId, ids);
        for (UnknownCandidate u : unknowns) {
            if (!u.cameraId().equals(cameraId)) {
                throw new InvalidRequestException("unknown " + u.eventId() + " is from camera " + u.cameraId()
                        + ", profile belongs to " + cameraId);
            }
        }

        // 붙이기 전: 저장된 대표 벡터가 살아 있는 감지에서 나오지 않은 사람인가 — 남은 감지의 평균은 엣지가 못 쓰는 값인데 저장된
        // 대표는 쓸 수 있는 값. 감지의 이벤트를 지웠는데 남은 감지로 대표를 만들 수 없어 저장된 것을 유지한 경우(DetectionRemoval 의
        // 예외 — 마지막 감지, 남은 벡터 없음·차원 불일치·상쇄)이고, 그 벡터는 지운 감지에서 온 것이다. 판정은 DetectionRemoval 과 같은
        // 평균·쓸 수 있음 규칙(Embeddings). 처음부터 벡터 없는 감지로 등록된 사람은 저장된 대표도 못 쓰는 값이라 해당하지 않는다(검토 12-08)
        float[] stored = store.storedEmbedding(profileId);
        boolean orphanVector = !Embeddings.usableByEdge(Embeddings.meanDirection(store.unknownsOf(profileId)))
                && Embeddings.usableByEdge(stored);
        long version = store.nextVersion(cameraId);
        assign(ids, profileId);
        List<UnknownCandidate> all = store.unknownsOf(profileId);   // 새로 붙인 것 포함
        float[] embedding = Embeddings.meanDirection(all);
        boolean rebuild = orphanVector && Embeddings.usableByEdge(embedding);
        if (!Embeddings.usableByEdge(embedding)) {
            // 붙인 후보 때문에 대표가 엣지가 못 쓰는 값이 되면(상쇄 등) 지금 <b>저장된</b> 대표를 유지한다 — 다시 계산한 "붙이기 전 평균"
            // 은 앞선 붙이기에서 이미 유지된 값과 다를 수 있다(2단계 상쇄). 다시 만든 적 있는 프로필의 Upsert 는 쓸 수 있는
            // embedding 을 반드시 싣는다(proto ProfileUpsert.rebuild_version 불변식).
            if (Embeddings.usableByEdge(stored)) {
                log.warn("profile {}: attached candidates give no usable mean vector -> kept the stored one", profileId);
                embedding = stored;
            } else {
                log.warn("profile {}: no usable mean vector after attach and none stored -> saved as computed", profileId);
            }
        }
        Snapshot snapshot = snapshotOf(profileId, all);
        store.updateRepresentation(profileId, embedding, snapshot.key(), snapshot.pinnedEventId(), version);
        if (rebuild) {
            // 엣지는 rebuild_version 이 같으면 서버 벡터를 쓰지 않고 이름 갱신 + 로컬 흡수만 한다(proto 적용 A) — 그대로 두면 지운
            // 감지에서 온 벡터가 엣지 갤러리에 남아 서버와 영영 갈린다. 새 벡터로 다시 만들게 한다(검토 12-07)
            store.markRebuild(profileId, version);
        }

        log.info("profile {} attached {} unknown(s) v{}", profileId, ids.size(), version);
        events.publishEvent(new ProfileChanged(profileId, cameraId, version, ProfileChanged.Kind.ATTACHED));
        return reload(profileId);
    }

    /**
     * 합쳐진 후보 하나를 뺀다(R2, 사용자 결정 12-04): 그 후보는 다시 "후보" 목록에 나오고, 프로필의 대표 벡터·사진은 남은 후보로
     * 다시 계산한다. 엣지 갤러리는 합친 벡터의 출처를 모르므로 뺀 후보의 벡터만 떼어 낼 수 없다 → {@code rebuild_version} 을
     * 남겨 동기화가 Remove+Upsert 쌍으로 엣지에서 다시 만들게 한다({@link JdbcProfileSyncStore}).
     * <ul>
     *   <li>마지막 후보는 뺄 수 없다(409) — 사람을 지우려면 삭제. 뺀 뒤 남은 후보로 엣지가 쓸 수 있는 대표 벡터를 만들 수 없을 때도
     *       409: 다시 만들기 Upsert 에 벡터가 없으면 엣지에는 Remove 만 남아 그 사람이 사라진다(proto ProfileUpsert 계약).</li>
     *   <li>뺀 후보에는 어느 사람에서 뺐는지 남긴다(detached_from) — "혹시 이 사람?" 제안이 방금 뺀 그 사람을 다시 권하지 않게.</li>
     *   <li>얼굴 데이터는 지우지 않는다(사람 삭제가 아님) — 후보로 돌아가 다른 사람에 붙이거나 새로 등록할 수 있어야 한다.
     *       나중에 원래 사람을 지워도 뺀 후보는 지우지 않는다: 삭제는 "그 사람으로 묶인 감지"의 얼굴 데이터를 지우는 것이고
     *       ({@link DetectionEraser#eraseLinkedTo} — profile_id 기준), 사용자가 그 사람이 아니라고 뺀 감지는 그 사람의 데이터가 아니다.
     *       그 후보 자신은 후보 목록에서 따로 지울 수 있어야 한다(후보 삭제·무시는 별도 기능).</li>
     * </ul>
     * 잠금 순서는 다른 변경과 같다: 프로필 → 그 후보 → 카운터. 남은 후보 행은 잠그지 않는다 — 그 행을 바꾸는 경로(attach·detach·
     * delete)는 모두 같은 프로필 잠금을 먼저 잡는다.
     */
    @Transactional
    public ProfileResult detach(long ownerId, String profileId, String eventId) {
        if (eventId == null || eventId.isBlank()) {
            throw new InvalidRequestException("eventId is required");
        }
        String cameraId = store.lockProfileCamera(ownerId, profileId)
                .orElseThrow(() -> new NotFoundException("profile not found: " + profileId));
        List<UnknownCandidate> target = store.lockUnknowns(ownerId, Set.of(eventId));
        if (target.isEmpty() || !profileId.equals(target.get(0).profileId())) {
            throw new NotFoundException("candidate not linked to this profile: " + eventId);
        }
        List<UnknownCandidate> linked = store.unknownsOf(profileId);
        // 이벤트를 지운 감지(unknownsOf 가 빼는 'deleted' 행)는 이미 대표 벡터의 재료가 아니다 — 빼도 평균이 그대로라 엣지에서 다시
        // 만들 이유가 없다(검토 12-08). 연결만 끊고 벡터를 지운다(detachUnknown)
        boolean deletedTarget = linked.stream().noneMatch(u -> u.eventId().equals(eventId));
        List<UnknownCandidate> remaining = linked.stream()
                .filter(u -> !u.eventId().equals(eventId)).toList();
        if (remaining.isEmpty()) {
            throw new ConflictException("last candidate of the profile — delete the profile instead", LAST_CANDIDATE);
        }
        float[] embedding = Embeddings.meanDirection(remaining);
        if (!Embeddings.usableByEdge(embedding)) {
            throw new ConflictException("the remaining candidates have no usable Re-ID vector — delete the profile instead",
                    INVALID_VECTOR);
        }

        long version = store.nextVersion(cameraId);
        if (store.detachUnknown(eventId, profileId) != 1) {
            throw new ConflictException("candidate changed concurrently, retry");   // 잠금 아래서는 일어나지 않아야 한다
        }
        Snapshot snapshot = snapshotOf(profileId, remaining);   // 고른 사진이 뺀 후보의 것이면 자동으로 돌아간다
        store.updateRepresentation(profileId, embedding, snapshot.key(), snapshot.pinnedEventId(), version);
        if (!deletedTarget) {
            store.markRebuild(profileId, version);
        }

        log.info("profile {} detached candidate {} v{} ({} left)", profileId, eventId, version, remaining.size());
        events.publishEvent(new ProfileChanged(profileId, cameraId, version, ProfileChanged.Kind.DETACHED));
        return reload(profileId);
    }

    /**
     * 대표 사진 고르기(R2 (b)): 이 사람에 묶인 후보 중 사진이 있는 것. 고른 값은 후보를 붙이거나 빼도 유지되고, 그 후보가 빠지면
     * 자동(가장 최근 사진)으로 돌아간다. version 은 올리지 않는다 — 사진은 엣지 동기화에 실리지 않고 검색 문장과도 무관해서,
     * 올리면 카메라 이벤트 전체 재렌더링 sweep(6-3 C)만 부른다. 화면 갱신은 SSE profile.changed(kind snapshot, 지금 version).
     * 묶이지 않은 후보·남의 것 404, 사진이 아직 없거나 지워진 후보 409(snapshot-unavailable).
     *
     * <p>원형 영역(V20, 대시보드 계약 12-04): {@code crop} 이 그 사진 위의 영역이 된다 — null(요청에 키가 없거나 null)이면 영역을
     * 지운다. 같은 eventId 를 다시 보내면 사진은 그대로 영역만 바뀐다. 영역은 그 사진에만 의미가 있어, 대표 사진이 바뀌는 다른 모든
     * 경로(자동 대표가 바뀜, 고른 후보를 뺌, 되돌리기, 사람 삭제)에서 지워진다({@link ProfileStore#updateSnapshot} 등).
     */
    @Transactional
    public ProfileResult pinSnapshot(long ownerId, String profileId, String eventId) {
        return pinSnapshot(ownerId, profileId, eventId, null);
    }

    @Transactional
    public ProfileResult pinSnapshot(long ownerId, String profileId, String eventId, SnapshotCrop crop) {
        if (eventId == null || eventId.isBlank()) {
            throw new InvalidRequestException("eventId is required");
        }
        String cameraId = store.lockProfileCamera(ownerId, profileId)
                .orElseThrow(() -> new NotFoundException("profile not found: " + profileId));
        List<UnknownCandidate> target = store.lockUnknowns(ownerId, Set.of(eventId));
        if (target.isEmpty() || !profileId.equals(target.get(0).profileId())) {
            throw new NotFoundException("candidate not linked to this profile: " + eventId);
        }
        String key = target.get(0).snapshotKey();
        if (key == null) {
            throw new ConflictException("this candidate has no photo yet", SNAPSHOT_UNAVAILABLE);
        }
        store.updateSnapshot(profileId, key, eventId);
        store.updateCrop(profileId, crop);
        return snapshotChanged(profileId, cameraId);
    }

    /** 대표 사진을 자동(묶인 후보 중 가장 최근 사진)으로 되돌린다. 이미 자동이어도 같은 결과(멱등). */
    @Transactional
    public ProfileResult unpinSnapshot(long ownerId, String profileId) {
        String cameraId = store.lockProfileCamera(ownerId, profileId)
                .orElseThrow(() -> new NotFoundException("profile not found: " + profileId));
        store.updateSnapshot(profileId, latestSnapshot(store.linkedCandidates(profileId)), null);
        store.updateCrop(profileId, null);   // 자동 사진이 우연히 같은 사진이어도 영역은 사용자가 고른 사진의 것
        return snapshotChanged(profileId, cameraId);
    }

    private ProfileResult snapshotChanged(String profileId, String cameraId) {
        ProfileResult p = reload(profileId);
        log.info("profile {} representative photo {}", profileId, p.snapshotPinned() ? "pinned" : "automatic");
        events.publishEvent(new ProfileChanged(profileId, cameraId, p.version(), ProfileChanged.Kind.SNAPSHOT));
        return p;
    }

    /**
     * 대표 사진: 사용자가 고른 후보가 아직 묶여 있고 사진이 있으면 그것, 아니면 자동(가장 최근 사진, 고른 값은 지운다).
     */
    private Snapshot snapshotOf(String profileId, List<UnknownCandidate> linked) {
        String pinned = store.findProfile(profileId).map(Profile::snapshotEventId).orElse(null);
        if (pinned != null) {
            for (UnknownCandidate u : linked) {
                if (u.eventId().equals(pinned) && u.snapshotKey() != null) {
                    return new Snapshot(u.snapshotKey(), pinned);
                }
            }
        }
        return new Snapshot(latestSnapshot(linked), null);
    }

    private record Snapshot(String key, String pinnedEventId) {
    }

    /**
     * 이름 변경. 정규화 뒤 지금 이름과 같으면 아무것도 바꾸지 않고 지금 상태를 돌려준다(중복 요청 계획 B2): version 을 올리면 엣지가
     * 변경분을 다시 받고, 카메라 profile version 이 바뀌어 그 카메라 이벤트 <b>전체</b>가 재렌더링 대상(6-3 C sweep)이 된다 — 연타
     * 한 번이 수천 건의 렌더링·비교를 부른다. 비교는 행 잠금 안에서 하므로 동시에 온 다른 이름 변경과 섞이지 않는다.
     * 대소문자만 다른 이름("Jisu" → "jisu")은 표기가 바뀌므로 변경이다.
     */
    @Transactional
    public ProfileResult rename(long ownerId, String profileId, String name) {
        String cleanName = validName(name);
        String cameraId = store.lockProfileCamera(ownerId, profileId)
                .orElseThrow(() -> new NotFoundException("profile not found: " + profileId));
        ProfileResult current = reload(profileId);
        if (cleanName.equals(current.name())) {
            return current;
        }
        long version = store.nextVersion(cameraId);
        store.updateName(profileId, cleanName, version);
        log.info("profile {} renamed v{}", profileId, version);
        events.publishEvent(new ProfileChanged(profileId, cameraId, version, ProfileChanged.Kind.RENAMED));
        return reload(profileId);
    }

    /**
     * tombstone 삭제. 행을 지우지 않는 이유: 엣지는 "since_version 이후 변경" 만 묻는다 — 행이 사라지면
     * 삭제가 변경분에 잡히지 않아 엣지 갤러리에 그 사람이 영원히 남는다(개인정보).
     * 그 사람의 생체 정보(묶인 감지의 얼굴 사진·Re-ID 벡터, events.raw 사본 포함)는 같은 트랜잭션에서 지운다 —
     * {@link DetectionEraser}. 묶인 감지 행은 앞의 잠금 순서 설명대로 카운터 뒤에 갱신한다.
     * 사용자가 직접 고친 이벤트 설명 중 이 이름이 든 것은 자동 문장으로 되돌린다(검토 S-3, 최선 노력 —
     * {@link EventTagService#revertOverridesNaming}). 이름은 tombstone 이 지우기 전에 읽는다.
     */
    @Transactional
    public void delete(long ownerId, String profileId) {
        String cameraId = store.lockProfileCamera(ownerId, profileId)
                .orElseThrow(() -> new NotFoundException("profile not found: " + profileId));
        String name = store.findProfile(profileId).map(Profile::name).orElse(null);
        long version = store.nextVersion(cameraId);
        store.markDeleted(profileId, version);
        eraser.eraseLinkedTo(profileId);
        int reverted = tags.revertOverridesNaming(ownerId, name);
        if (reverted > 0) {
            log.info("profile {} deletion reverted {} edited description(s)", profileId, reverted);
        }
        log.info("profile {} deleted (tombstone) v{}", profileId, version);
        events.publishEvent(new ProfileChanged(profileId, cameraId, version, ProfileChanged.Kind.DELETED));
    }

    // ------------------------------------------------------------------ 규칙

    /**
     * 잠근 뒤 검사: 없거나 남의 것이면 404 (구분하지 않음), 이미 다른 프로필에 묶였으면 409.
     * 잠금 덕분에 검사와 연결 사이에 끼어들 수 없다.
     */
    private List<UnknownCandidate> lockAvailableUnknowns(long ownerId, Set<String> ids) {
        List<UnknownCandidate> unknowns = store.lockUnknowns(ownerId, ids);
        if (unknowns.size() != ids.size()) {
            Set<String> found = unknowns.stream().map(UnknownCandidate::eventId).collect(Collectors.toSet());
            Set<String> missing = new LinkedHashSet<>(ids);
            missing.removeAll(found);
            throw new NotFoundException("unknown not found: " + missing);
        }
        List<String> taken = unknowns.stream().filter(u -> u.profileId() != null)
                .map(UnknownCandidate::eventId).toList();
        if (!taken.isEmpty()) {
            throw new ConflictException("already assigned to a profile: " + taken);
        }
        return unknowns;
    }

    private void assign(Set<String> ids, String profileId) {
        int assigned = store.assignUnknowns(ids, profileId);
        if (assigned != ids.size()) {
            // 잠금 아래서는 일어나지 않아야 한다 — 일어나면 트랜잭션 전체를 되돌린다
            throw new ConflictException("unknowns changed concurrently, retry");
        }
    }

    private static String latestSnapshot(List<UnknownCandidate> unknowns) {
        return unknowns.stream()
                .filter(u -> u.snapshotKey() != null)
                .max((a, b) -> a.detectedAt().compareTo(b.detectedAt()))
                .map(UnknownCandidate::snapshotKey)
                .orElse(null);
    }

    /**
     * 검색 파서와 같은 정규화({@link TextNormalizer} — NFC, 보이지 않는 글자 제거, 전각 ASCII, \p{Z} 공백 → 공백) 뒤 앞뒤 공백 제거.
     * NBSP(U+00A0)·폭 없는 공백(U+200B)·BOM·한글 채움 문자처럼 isBlank 가 공백으로 보지 않거나 화면에 안 보이는 글자뿐인 이름도 빈
     * 이름으로 거부한다(6-3 A 검토 M1·S-2). 저장도 정규화된 값으로 — 검색어의 이름과 같은 글자.
     */
    private static String validName(String name) {
        String trimmed = TextNormalizer.normalize(name).strip();
        if (trimmed.isEmpty()) {
            throw new InvalidRequestException("name is required");
        }
        if (trimmed.length() > MAX_NAME_LENGTH) {
            throw new InvalidRequestException("name must be at most " + MAX_NAME_LENGTH + " characters");
        }
        return trimmed;
    }

    private static Set<String> validIds(List<String> ids) {
        if (ids == null || ids.isEmpty()) {
            throw new InvalidRequestException("unknownEventIds is required");
        }
        Set<String> unique = new LinkedHashSet<>();
        for (String id : ids) {
            if (id == null || id.isBlank()) {
                throw new InvalidRequestException("unknownEventIds must not contain blanks");
            }
            unique.add(id);
        }
        if (unique.size() > MAX_UNKNOWNS_PER_REQUEST) {
            throw new InvalidRequestException("at most " + MAX_UNKNOWNS_PER_REQUEST + " unknowns per request");
        }
        return unique;
    }

    // ------------------------------------------------------------------ 결과 변환 (저장 모델 → 서비스 결과)

    /** 방금 쓴 프로필을 다시 읽는다 — localIds(집계)·created_at(now()) 은 DB 가 만든 값이라. */
    private ProfileResult reload(String profileId) {
        return toProfileResult(store.findProfile(profileId).orElseThrow());
    }

    private ProfileResult toProfileResult(Profile p) {
        return new ProfileResult(p.profileId(), p.cameraId(), p.name(), linkOf(p.snapshotKey()),
                p.localIds(), p.version(), p.createdAt(), p.updatedAt(), p.snapshotEventId() != null, p.snapshotCrop());
    }

    /**
     * 제안이 삭제된 사람을 가리키면(서버 id 로 직접, 또는 로컬 id 의 대상 감지가 삭제된 사람에 묶임) 제안 없음 — 사용자가 지운
     * 사람을 "혹시 이 사람?" 으로 다시 권하지 않고, 지워진 후보를 "비슷한 후보" 로 가리키지 않는다(12-04 시험 F1). 더 오래된
     * 링크로 내려가 다른 사람을 권하지도 않는다(as-of 규칙). 점수만 남기면 화면이 대상 없는 "비슷함" 을 보인다 → 통째로 null.
     */
    private CandidateResult toCandidateResult(UnknownCandidate u,
                                              Map<ProfileStore.SuggestionRef, ProfileStore.SuggestionTarget> targets) {
        ProfileStore.SuggestionTarget target = hasSuggestion(u) ? targets.get(suggestionRef(u)) : null;
        CandidateResult.Suggestion suggestion = !hasSuggestion(u) || (target != null && target.deleted())
                || detachedFromTarget(u, target) ? null : suggestionOf(u, target);
        return new CandidateResult(u.eventId(), u.cameraId(), u.localId(), u.detectedAt(),
                linkOf(u.snapshotKey()), suggestion);
    }

    /**
     * 사용자가 이 후보를 그 사람에서 뺐다(R2) → 같은 사람을 다시 권하지 않는다. 다른 후보·다른 사람을 가리키는 제안은 그대로.
     * 제안이 통째로 null 인 이유는 삭제된 사람과 같다(점수만 남기면 대상 없는 "비슷함").
     */
    private static boolean detachedFromTarget(UnknownCandidate u, ProfileStore.SuggestionTarget target) {
        return u.detachedFrom() != null && target != null && u.detachedFrom().equals(target.profileId());
    }

    /** 엣지가 비교 후보를 보냈는가 (점수 없음 = -1 은 "비교할 갤러리가 비어 있었음"). */
    private static boolean hasSuggestion(UnknownCandidate u) {
        return u.bestProfileId() != null && u.bestScore() >= 0;
    }

    private static ProfileStore.SuggestionRef suggestionRef(UnknownCandidate u) {
        return new ProfileStore.SuggestionRef(u.cameraId(), u.bestProfileId(), u.detectedAt());
    }

    /**
     * 풀렸으면 서버 프로필(id + 이름), 못 풀었으면 엣지가 보낸 id 그대로(profileId = 로컬 id, name null — 기존 응답과 같아
     * 화면이 "다른 후보와 비슷함" 으로 쓴다). localId 는 엣지가 로컬 id 로 보냈을 때 그 id(풀렸든 아니든) —
     * 서버 프로필 id 로 직접 보냈으면 null.
     */
    private static CandidateResult.Suggestion suggestionOf(UnknownCandidate u, ProfileStore.SuggestionTarget target) {
        if (target == null) {
            return new CandidateResult.Suggestion(u.bestProfileId(), null, u.bestProfileId(), u.bestScore(), null);
        }
        // 대상 감지가 이 후보 자신이면 "다른 후보" 가 아니다 → null (규칙상 더 오래된 행으로 내려가지 않는다)
        String targetEventId = u.eventId().equals(target.targetEventId()) ? null : target.targetEventId();
        if (target.profileId() == null) {   // 로컬 id 가 아직 사람에 안 묶임 — 이름 없이 그 감지 행만
            return new CandidateResult.Suggestion(u.bestProfileId(), null, u.bestProfileId(), u.bestScore(), targetEventId);
        }
        return new CandidateResult.Suggestion(target.profileId(), target.name(),
                target.direct() ? null : u.bestProfileId(), u.bestScore(), targetEventId);
    }

    /**
     * 저장소 key → 시간 제한 링크. 서명은 로컬 계산이지만 자격 증명이 필요하다 — 받지 못하면(AWS 역할 등, 로그는 저장소가 남긴다)
     * 그 링크만 null 이고 목록은 그대로 준다.
     */
    private String linkOf(String snapshotKey) {
        if (snapshotKey == null) {
            return null;
        }
        try {
            return storage.downloadUrl(snapshotKey);
        } catch (ObjectStorageException e) {
            return null;
        }
    }
}