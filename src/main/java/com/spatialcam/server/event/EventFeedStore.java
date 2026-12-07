package com.spatialcam.server.event;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 이벤트 피드 조회 포트 (읽기 전용). 저장 포트({@link EventStore}, gRPC 수신용)와 나눈 이유: 수신은 쓰기 한 문장,
 * 피드는 여러 테이블을 엮는 조회라 관심사가 다르다 — 한쪽을 바꿀 때 다른 쪽이 흔들리지 않게.
 */
public interface EventFeedStore {

    /**
     * 더 보기 커서 — 직전 페이지 마지막 항목의 (발생 시각, event_id). 정렬 (wall_time desc, event_id desc)과 같은 순서라
     * {@code (wall_time, event_id) < (before, beforeId)} 로 이어진다. beforeId 가 null 이면 이전 계약: {@code wall_time < before}.
     */
    record Cursor(Instant before, String beforeId) {

        /** null = 커서 없음(가장 최근부터). beforeId 만 있거나 빈 값이면 InvalidRequestException(→ 400). */
        public static Cursor of(Instant before, String beforeId) {
            if (beforeId != null && (before == null || beforeId.isBlank())) {
                throw new com.spatialcam.server.common.InvalidRequestException(
                        "beforeId must be a non-empty event id sent together with before");
            }
            return before == null ? null : new Cursor(before, beforeId);
        }
    }

    /**
     * 그 사용자가 소유한 카메라의 이벤트, 최근 발생부터.
     *
     * @param cursor null 이면 가장 최근부터, 아니면 그 커서 이후 것만 (더 보기, {@link Cursor})
     */
    List<FeedRow> recent(long ownerId, Cursor cursor, int limit);

    /**
     * 내 카메라의 살아 있는(삭제되지 않은) 프로필이면 그 카메라 id. 남의 프로필·없는 id·삭제된 프로필은 empty — 호출자가 셋을
     * 구분하지 않고 404 로 낸다(남의 프로필이 있는지 알려 주지 않게).
     */
    Optional<String> liveProfileCamera(long ownerId, String profileId);

    /**
     * {@link #recent} 와 같은 행·같은 순서·같은 더 보기에, 그 사람이 <b>나온</b>(주체든 동반 대상이든) 배회·낙상·이동 이벤트만.
     * 사람 판정은 검색의 사람 조건과 같은 조각({@link com.spatialcam.server.profile.LocalIdResolution#personRows()} — as-of).
     *
     * @param cameraId 그 프로필의 카메라({@link #liveProfileCamera} 결과). 내 카메라 조건은 여기서도 다시 건다
     */
    List<FeedRow> recentWithPerson(long ownerId, String cameraId, String profileId, Cursor cursor, int limit);

    /**
     * 주어진 이벤트들의 피드 행(검색 결과 표시용 — 피드와 같은 모양·같은 이름 규칙). 내 카메라 것만, 순서는 보장하지 않는다
     * (호출자가 검색 순위대로 다시 놓는다). 남의 이벤트 id·없는 id 는 결과에 없다.
     */
    List<FeedRow> byIds(long ownerId, Collection<String> eventIds);

    /** 읽음 지점 이후에 서버가 받은 내 카메라 이벤트 수 (읽음 지점이 없으면 전부). */
    long unreadCount(long ownerId);

    /**
     * 읽음 지점을 그 이벤트들 중 내 카메라 것의 최대 received_at 으로 옮긴다 — 앞으로만 (이미 더 뒤까지 봤으면 그대로).
     * 없는 id·남의 id 는 무시한다.
     *
     * @return false = 내 카메라 이벤트가 하나도 없음
     */
    boolean markSeen(long ownerId, Collection<String> eventIds);

    /**
     * 그 이벤트들의 함께 있던 대상(event_participants 의 COMPANION), 이벤트별로 엣지 순서. 이름은 피드 주체와 같은 규칙
     * (발생 시각 기준, 사람 클래스만). 내 카메라 것만 — 남의 이벤트 id 는 결과에 없다. 대상이 없는 이벤트는 맵에 없다.
     */
    Map<String, List<CompanionRow>> companions(long ownerId, Collection<String> eventIds);

    /**
     * @param localId    엣지가 보낸 id. 사람 클래스가 아니면 null
     * @param profileId  등록된 사람으로 풀렸으면 서버 프로필 id, 아니면 null (삭제된 프로필도 null)
     * @param personName 등록 이름, 모르면 null
     */
    record CompanionRow(int classId, String localId, String profileId, String personName) {
    }

    /**
     * 새 이벤트의 접기 관계(SSE event.created 에 싣는다). 같은 카메라 안에서만 본다.
     *
     * @param folds      이 카드로 접혀 목록에서 빠지는 id 들 — 이 STARTED 로 접힌 SETTLED 들(판정 순), 그리고 이 ENDED 로 접힌 같은
     *                   체류의 STARTED 들(발생 순, 체류 카드 접기 12-07). 화면은 그 카드를 지운다. 없으면 빈 목록
     * @param foldedInto 이 이벤트를 접은 카드 — 늦게 도착한 SETTLED 면 STARTED, ENDED 보다 늦게 도착한 STARTED 면 그 ENDED.
     *                   화면은 그리지 않는다. 없으면 null
     */
    record Folds(java.util.List<String> folds, String foldedInto) {
        public static final Folds NONE = new Folds(java.util.List.of(), null);
    }

    Folds foldsOf(String cameraId, String eventId);

    /**
     * 이 STARTED 를 접은 같은 체류의 ENDED(그 카메라 안, 가장 이른 것) — 체류 접기가 꺼져 있거나 STARTED 가 아니거나 아직 안 끝났으면
     * 비어 있다. STARTED 쪽의 변화(설명 수정, 늦게 온 SETTLED)가 ENDED 카드의 표시를 바꿀 때 그 ENDED 에도 event.updated 를 보내려고
     * 쓴다(검토 N6).
     */
    default Optional<String> stayEndOf(String cameraId, String startedId) {
        return Optional.empty();
    }

    /**
     * 저장 모델 (오브젝트 키 그대로 — 링크는 서비스가 만든다).
     *
     * @param localId    엣지가 보낸 profile_id (보통 카메라 로컬 unknown-N). 주체가 사람 클래스가 아니면 null
     * @param personName 등록된 사람 이름 ({@link com.spatialcam.server.profile.LocalIdResolution} 규칙 — 발생 시각 기준).
     *                   모르면 null
     * @param clipKey    클립 오브젝트 키. 클립이 아직 안 왔으면 null
     * @param unread     읽음 지점 이후에 서버가 받은 이벤트
     * @param arrivedViaId   이 STARTED 로 접힌 SETTLED({@link EventFolds}) — 없으면 null. arrivedViaTime 은 그 발생 시각.
     *                       ENDED 는 같은 체류 STARTED 의 값을 물려받는다(체류 카드 접기)
     * @param foldedInto     이 SETTLED 를 접은 STARTED, 또는 이 STARTED 를 접은 같은 체류의 ENDED — 없으면 null(피드·사람별 목록에는
     *                       접힌 행이 없으니 id 조회에서만 값이 있다)
     * @param stayStartId    이 ENDED 와 같은 체류(같은 카메라·episode_id)의 STARTED 중 가장 이른 것 — 없으면 null.
     *                       stayStartTime 은 그 발생 시각(머물기 시작한 때)
     */
    record FeedRow(String eventId, String cameraId, int type, int classId, Instant occurredAt,
                   String localId, String personName,
                   String clipKey, String clipContentType, Instant clipStartTime, Instant clipEndTime,
                   Instant clipEventTime, String keyframeKey, String snapshotKey, boolean unread, String phase,
                   Double dwellSec, String arrivedViaId, Instant arrivedViaTime, String foldedInto,
                   String stayStartId, Instant stayStartTime) {
    }
}
