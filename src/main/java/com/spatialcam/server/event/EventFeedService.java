package com.spatialcam.server.event;

import java.time.Instant;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.spatialcam.edge.event.v1.EventType;
import com.spatialcam.server.common.InvalidRequestException;
import com.spatialcam.server.common.NotFoundException;
import com.spatialcam.server.storage.ObjectStorage;
import com.spatialcam.server.storage.ObjectStorageException;

/**
 * 이벤트 피드 업무: 내 카메라의 최근 이벤트 + 사람 이름 + 클립·대표 프레임 링크.
 *
 * <p>링크(presigned URL, 10분)는 여기서 만든다 — "재생 링크" 는 업무 기능이다(4c 의 썸네일 링크와 같은 규칙).
 * 로컬 서명 계산이라 스토리지에 접속하지 않는다. 만료된 링크는 클라이언트가 목록을 다시 받으면 새로 생긴다.
 */
@Service
@RequiredArgsConstructor
public class EventFeedService {

    static final int MAX_LIMIT = 200;
    /** seen 요청 1건의 id 상한 = 피드 한 번에 받을 수 있는 최대 개수. */
    static final int MAX_SEEN_IDS = 200;
    /** seen 의 id 1개 길이 상한 — 엣지 event_id("&lt;camera_id&gt;-&lt;start_ms&gt;-&lt;seq&gt;", proto 주석)보다 넉넉하게, 요청 크기는 묶어 둔다. */
    static final int MAX_EVENT_ID_LENGTH = 128;
    /** 사람별 목록의 profileId 길이 상한 — 서버 발급 id("p-" + UUID)보다 넉넉하게, 요청 크기만 묶는다. */
    static final int MAX_PROFILE_ID_LENGTH = 64;
    private static final String TYPE_PREFIX = "EVENT_TYPE_";

    /** 사람이 처음 감지된 이벤트(UNKNOWN_DETECTED)의 설명 — 렌더러의 표기("등록되지 않은 사람")와 같은 말(사용자 결정 ②). */
    static final String UNKNOWN_DETECTED_DESCRIPTION = "등록되지 않은 사람이 감지되었다.";
    private static final int TYPE_UNKNOWN_DETECTED = EventType.EVENT_TYPE_UNKNOWN_DETECTED_VALUE;
    private static final Set<Integer> RENDERED_TYPES = Set.of(EventType.EVENT_TYPE_LOITERING_VALUE,
            EventType.EVENT_TYPE_FALL_VALUE, EventType.EVENT_TYPE_TRANSIT_VALUE);
    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(EventFeedService.class);

    private final EventFeedStore store;
    /** 클립 재생 시작 위치(S2) — 피드·사람별·검색이 모두 이 결과 변환을 지나므로 계산은 여기 한 곳. */
    private final ClipPlayStart playStart;
    private final ObjectStorage storage;
    /** description = 인덱싱과 같은 렌더러 문장(6-3 E) — 피드·검색·RAG 가 한 정의를 쓴다. */
    private final com.spatialcam.server.search.RenderInputStore renderInputs;
    private final com.spatialcam.server.search.KoreanSentenceRenderer renderer;
    /** 체류 전체 영상(연속 녹화 조각)의 재생 정보 — LOITERING 항목의 recording. */
    private final com.spatialcam.server.recording.RecordingService recordings;

    /**
     * 이벤트 목록 + 항목별 함께 있던 대상. 대상은 페이지의 이벤트 id 로 한 번 더 조회해 붙인다(항목마다 조회하는 N+1 없음,
     * 같은 읽기 전용 트랜잭션이라 두 조회가 같은 시점을 본다).
     */
    @Transactional(readOnly = true)
    public List<EventResult> recent(long ownerId, EventFeedStore.Cursor cursor, int limit) {
        return results(ownerId, store.recent(ownerId, cursor, bounded(limit)));
    }

    /**
     * 등록된 사람 한 명이 나온 이벤트(주체든 동반 대상이든 — 사용자 결정 12-03 "주인공이든 아니든 다"), 피드와 같은 모양·순서·더 보기.
     * 종류는 배회·낙상·이동(검색 대상과 같다). 사람 판정은 검색의 사람 조건과 같은 as-of 규칙이라 등록 전에 찍힌 이벤트도 나온다.
     *
     * @throws InvalidRequestException profileId 가 비었거나 {@value #MAX_PROFILE_ID_LENGTH}자 초과 (→ 400)
     * @throws NotFoundException       내 카메라의 살아 있는 프로필이 아님 — 없음·남의 것·삭제됨을 구분하지 않는다 (→ 404)
     */
    @Transactional(readOnly = true)
    public List<EventResult> recentWithPerson(long ownerId, String profileId, EventFeedStore.Cursor cursor, int limit) {
        if (profileId == null || profileId.isBlank()) {
            throw new InvalidRequestException("profileId must not be blank");
        }
        if (profileId.length() > MAX_PROFILE_ID_LENGTH) {
            throw new InvalidRequestException("profileId must be at most " + MAX_PROFILE_ID_LENGTH + " characters");
        }
        String cameraId = store.liveProfileCamera(ownerId, profileId)
                .orElseThrow(() -> new NotFoundException("profile not found"));
        return results(ownerId, store.recentWithPerson(ownerId, cameraId, profileId, cursor, bounded(limit)));
    }

    private static int bounded(int limit) {
        return Math.max(1, Math.min(limit, MAX_LIMIT));
    }

    private List<EventResult> results(long ownerId, List<EventFeedStore.FeedRow> rows) {
        Map<String, List<EventFeedStore.CompanionRow>> companions = rows.isEmpty()
                ? Map.of()
                : store.companions(ownerId, rows.stream().map(EventFeedStore.FeedRow::eventId).toList());
        Map<String, String> descriptions = descriptions(rows);
        Map<String, com.spatialcam.server.recording.RecordingService.Recording> recording = recordings(rows);
        java.util.function.Function<String, String> link = pageLinks();
        return rows.stream().map(r -> toResult(r, companions.getOrDefault(r.eventId(), List.of()),
                descriptions.get(r.eventId()), recording.get(r.eventId()), link)).toList();
    }

    /**
     * 검색 결과 표시: 주어진 이벤트들을 피드와 같은 모양으로, <b>주어진 순서대로</b>(검색 순위). 내 카메라 것만 — 남의 id·없는 id 는
     * 빠진다(검색 쪽 카메라 필터에 더한 두 번째 소유 확인). 같은 읽기 전용 트랜잭션에서 동반 대상까지.
     */
    @Transactional(readOnly = true)
    public List<EventResult> byIds(long ownerId, List<String> eventIds) {
        if (eventIds.isEmpty()) {
            return List.of();
        }
        Map<String, EventFeedStore.FeedRow> rows = new java.util.HashMap<>();
        store.byIds(ownerId, eventIds).forEach(r -> rows.put(r.eventId(), r));
        Map<String, List<EventFeedStore.CompanionRow>> companions = rows.isEmpty()
                ? Map.of()
                : store.companions(ownerId, rows.keySet());
        Map<String, String> descriptions = descriptions(rows.values());
        Map<String, com.spatialcam.server.recording.RecordingService.Recording> recording = recordings(rows.values());
        java.util.function.Function<String, String> link = pageLinks();
        return eventIds.stream().filter(rows::containsKey).distinct()
                .map(id -> toResult(rows.get(id), companions.getOrDefault(id, List.of()), descriptions.get(id),
                        recording.get(id), link)).toList();
    }

    /**
     * LOITERING 항목만 묻는다. 실패하면 recording 없이 목록을 준다(조각 재생은 부가 기능 — 피드 전체가 500 이 되지 않게).
     */
    private Map<String, com.spatialcam.server.recording.RecordingService.Recording> recordings(
            Collection<EventFeedStore.FeedRow> rows) {
        List<String> stays = rows.stream().filter(r -> loitering(r.type())).map(EventFeedStore.FeedRow::eventId).toList();
        if (stays.isEmpty()) {
            return Map.of();
        }
        try {
            return recordings.forEvents(stays);
        } catch (RuntimeException e) {
            log.warn("feed: could not load stay recordings: {}", e.getClass().getSimpleName());
            return Map.of();
        }
    }

    /**
     * 화면 설명 문장(6-3 E, 미결 5): 인덱싱 대상(배회·낙상·이동)은 RAG 와 같은 렌더러 문장 — 읽을 때 계산하므로 이름 변경이 바로
     * 보이고, 엣지 태그(영어·좌표·로컬 id)는 화면에 나가지 않는다. 사람 첫 감지는 고정 문구, 서버가 모르는 종류는 null.
     * 렌더 입력은 페이지의 이벤트를 한 번에 읽는다(같은 읽기 전용 트랜잭션).
     *
     * <p>체류 카드 접기(12-07 사용자 결정 2): 떠난 뒤에는 ENDED 카드만 보이므로, 머무는 중에 STARTED 카드에 써 둔 설명 수정본이
     * 사라지지 않게 — ENDED 에 자기 수정본이 없고 같은 체류의 STARTED({@code stayStartId})에 있으면 그 문장을 보여 준다. <b>표시할 때만</b>
     * 이다: 수정본 행을 복사하지 않고 색인·{@link EventTagService} 는 그대로라, ENDED 를 고치면 ENDED 수정본이 이기고 STARTED 수정본이
     * 지워지면(프로필 삭제의 이름 정리) 다음 조회부터 바로 빠진다. STARTED 의 입력도 같은 조회에 얹어 읽는다(문장 수는 그대로).
     */
    private Map<String, String> descriptions(Collection<EventFeedStore.FeedRow> rows) {
        List<String> indexed = rows.stream()
                .filter(r -> RENDERED_TYPES.contains(r.type()))
                .map(EventFeedStore.FeedRow::eventId).toList();
        Map<String, String> stayStarts = new java.util.HashMap<>();
        rows.stream().filter(r -> loitering(r.type()) && r.stayStartId() != null)
                .forEach(r -> stayStarts.put(r.eventId(), r.stayStartId()));
        Map<String, String> out = new java.util.HashMap<>();
        if (!indexed.isEmpty()) {
            Set<String> wanted = new LinkedHashSet<>(indexed);
            wanted.addAll(stayStarts.values());
            Map<String, com.spatialcam.server.search.RenderInput> inputs = renderInputs.loadAll(wanted);
            for (String id : indexed) {
                com.spatialcam.server.search.RenderInput in = inputs.get(id);
                if (in == null) {
                    continue;
                }
                String startId = stayStarts.get(id);
                try {
                    out.put(id, renderer.render(orStartedOverride(in, startId == null ? null : inputs.get(startId)))
                            .sentence());
                } catch (RuntimeException e) {
                    // 한 이벤트의 데이터 때문에 페이지 전체가 500 이 되지 않게 — 그 항목만 설명 없음. 문장·이름은 로그에 없음
                    log.warn("feed: could not render the description of event {}: {}", id, e.getClass().getSimpleName());
                }
            }
        }
        rows.stream().filter(r -> r.type() == TYPE_UNKNOWN_DETECTED)
                .forEach(r -> out.put(r.eventId(), UNKNOWN_DETECTED_DESCRIPTION));
        return out;
    }

    /** ENDED 의 입력에 수정본이 없고 같은 체류 STARTED 의 입력에 있으면 STARTED 의 것(렌더러는 수정본을 그대로 문장으로 쓴다). */
    private static com.spatialcam.server.search.RenderInput orStartedOverride(
            com.spatialcam.server.search.RenderInput own, com.spatialcam.server.search.RenderInput started) {
        boolean ownHasNone = own.tagOverride() == null || own.tagOverride().isBlank();
        boolean startedHasOne = started != null && started.tagOverride() != null && !started.tagOverride().isBlank();
        return ownHasNone && startedHasOne ? started : own;
    }

    @Transactional(readOnly = true)
    public long unreadCount(long ownerId) {
        return store.unreadCount(ownerId);
    }

    /**
     * "이것들을 봤다" — 클라이언트가 화면에 실제로 보여 준 항목들. 읽음 지점은 그중 서버가 <b>가장 늦게 받은</b> 것의
     * received_at 까지 (앞으로만). 서버 현재 시각을 쓰지 않는 이유는 V7 주석.
     *
     * <p>목록을 받는 이유: 피드는 발생 시각순인데 지점은 수신 시각이라, 맨 위 항목 하나만 받으면 그보다 늦게 도착한 옛 이벤트
     * (엣지 재연결 후 backlog)를 지점이 영영 못 넘는다 — 화면에서 봐도 계속 안 읽음으로 남는다. 보여 준 집합을 받으면 그
     * 문제만 정확히 고쳐진다. 한계(지점 방식이라 남음): 보여 준 것보다 먼저 도착했지만 아직 펼치지 않은 옛 이벤트도 같이
     * 읽음이 된다 — 낙상은 수신 즉시 SSE 토스트가 따로 뜬다.
     *
     * @param eventIds    보여 준 항목 id 들. 중복은 합쳐서 한 번으로 친다(개수 상한은 보낸 목록 길이 기준)
     * @param lastEventId 이전 계약(항목 1개). eventIds 와 함께 오면 합친다
     * @throws InvalidRequestException 둘 다 없음(또는 빈 목록만) / null·빈 id / id 가 {@value #MAX_EVENT_ID_LENGTH}자 초과 /
     *                                 eventIds 가 {@value #MAX_SEEN_IDS}개 초과 (→ 400)
     * @throws NotFoundException       내 이벤트가 하나도 없음 — 없는 id·남의 id 만 옴 (→ 404, 구분 없음).
     *                                 일부만 내 것이면 그것들로 옮기고 나머지는 무시한다(그사이 사라진 항목이 섞여도 동작)
     */
    @Transactional
    public void markSeen(long ownerId, String lastEventId, List<String> eventIds) {
        Set<String> ids = new LinkedHashSet<>();
        if (eventIds != null) {
            if (eventIds.size() > MAX_SEEN_IDS) {
                throw new InvalidRequestException("at most " + MAX_SEEN_IDS + " eventIds");
            }
            for (String id : eventIds) {
                ids.add(checkedId(id, "eventIds"));
            }
        }
        if (lastEventId != null) {
            ids.add(checkedId(lastEventId, "lastEventId"));
        }
        if (ids.isEmpty()) {
            throw new InvalidRequestException("eventIds or lastEventId is required");
        }
        if (!store.markSeen(ownerId, ids)) {
            throw new NotFoundException("none of the " + ids.size() + " events found");
        }
    }

    private static String checkedId(String id, String field) {
        if (id == null || id.isBlank()) {
            throw new InvalidRequestException(field + " must not contain blank ids");
        }
        if (id.length() > MAX_EVENT_ID_LENGTH) {
            throw new InvalidRequestException(field + " ids must be at most " + MAX_EVENT_ID_LENGTH + " characters");
        }
        return id;
    }

    private EventResult toResult(EventFeedStore.FeedRow r, List<EventFeedStore.CompanionRow> companions,
                                 String description, com.spatialcam.server.recording.RecordingService.Recording recording,
                                 java.util.function.Function<String, String> link) {
        EventResult.Clip clip = r.clipKey() == null ? null : new EventResult.Clip(
                link.apply(r.clipKey()), r.clipContentType(), r.clipStartTime(), r.clipEventTime(), link.apply(r.keyframeKey()),
                playStart.seconds(r.type(), r.phase(), r.occurredAt(), r.clipStartTime(), r.clipEndTime()));
        return new EventResult(r.eventId(), r.cameraId(), typeName(r.type()), r.type(), r.classId(), r.occurredAt(),
                description, r.localId(), r.personName(), clip,
                link.apply(r.snapshotKey()), r.unread(),
                companions.stream().map(c -> new EventResult.Companion(c.classId(), c.localId(), c.profileId(),
                        c.personName())).toList(),
                loitering(r.type()) ? com.spatialcam.server.search.JdbcRenderInputStore.phase(r.phase()).name() : null,
                loitering(r.type()) ? r.dwellSec() : null,
                r.arrivedViaId() == null ? null : new EventResult.ArrivedVia(r.arrivedViaId(), r.arrivedViaTime()),
                r.foldedInto(),
                recording == null ? null : new EventResult.Recording(recording.hls(), recording.live(), recording.inSec(),
                        recording.outSec(), link.apply(recording.posterKey())),
                loitering(r.type()) && r.stayStartId() != null
                        ? new EventResult.StayStart(r.stayStartId(), r.stayStartTime()) : null);
    }

    private static boolean loitering(int type) {
        return type == EventType.EVENT_TYPE_LOITERING.getNumber();
    }

    /**
     * 한 응답(페이지) 안에서 같은 key 는 한 번만 서명한다 — 체류 포스터는 STARTED 의 clip.keyframeUrl·STARTED poster·ENDED poster 로
     * 같은 key 가 세 번 나오는데, 매번 서명하면 URL 이 달라 브라우저가 같은 사진을 따로 받는다. 서명 실패(null)는 기억하지 않는다.
     * 요청마다 새로 만든다(링크 수명 10분 — 페이지를 넘어 재사용하지 않는다).
     */
    private java.util.function.Function<String, String> pageLinks() {
        Map<String, String> signed = new java.util.HashMap<>();
        return key -> key == null ? null : signed.computeIfAbsent(key, this::link);
    }

    /**
     * 저장소 key → 시간 제한 링크. 서명에 실패하면(AWS 역할 자격 증명을 받지 못함 등 — 로그는 저장소가 남긴다) 그 링크만 null —
     * 목록은 그대로 준다(링크 하나 때문에 피드 전체가 500 이 되지 않게). 화면은 링크 없는 항목을 "영상 없음" 처럼 보여 준다.
     */
    private String link(String key) {
        if (key == null) {
            return null;
        }
        try {
            return storage.downloadUrl(key);
        } catch (ObjectStorageException e) {
            return null;
        }
    }

    /**
     * 화면용 종류 이름 = proto EventType 에서 EVENT_TYPE_ 을 뗀 것 ("FALL", "LOITERING", "TRANSIT", "UNKNOWN_DETECTED").
     * 대시보드가 이 문자열로 알림을 고른다(예: "FALL" → 낙상 토스트). 서버가 모르는 값(엣지가 먼저 추가한 종류)은 "UNRECOGNIZED" — 숫자는 typeCode 로
     * 함께 준다(4a 의 forward-compat: 모르는 종류도 저장·표시는 한다).
     */
    public static String typeName(int code) {
        EventType t = EventType.forNumber(code);
        return t == null ? "UNRECOGNIZED" : t.name().replaceFirst("^" + TYPE_PREFIX, "");
    }

    /**
     * 서비스 결과 (오브젝트 키 대신 링크).
     *
     * @param classId     주체의 클래스(COCO: 0 사람, 15 고양이, 16 개 …) — 엣지가 보낸 값 그대로
     * @param description 화면 설명 문장 — 배회·낙상·이동은 서버 렌더러의 한국어 문장(RAG 인덱싱과 같은 문장, 이름·가구 위치 포함,
     *                    읽을 때 계산), 사람 첫 감지는 고정 문구, 그 밖의 종류는 null. 엣지 태그(semantic_tag)는 화면에 쓰지 않는다
     * @param localId     엣지가 보낸 사람 id (unknown-N 등) — 이름이 없을 때 표시용
     * @param personName  등록된 이름, 모르면 null
     * @param clip        클립이 아직 안 왔으면 null (도착하면 event.updated 신호)
     * @param snapshotUrl UNKNOWN_DETECTED 이벤트의 사람 사진(스냅샷) 링크 — 클립 대신 이것이 있다. 업로드 전·없음·다른 종류면 null.
     *                    후보 목록(/api/unknowns)과 같은 링크 규칙(로컬 서명, 시간 제한). 저장되면 SSE event.updated(클립 도착과 같은 신호).
     *                    프로필을 지우면 그 사람의 감지 사진은 지워지고(DetectionEraser) 그 사람의 UNKNOWN_DETECTED 항목도 피드에서 빠진다
     * @param unread      읽음 지점 이후에 서버가 받은 이벤트
     * @param companions  장면에 함께 있던 대상 (주체 제외, 엣지 순서). 없으면 빈 목록
     * @param phase       LOITERING 만 "STARTED" / "ENDED"(문장 렌더러와 같은 해석 — 모르는 값·UNSPECIFIED 는 STARTED), 다른 종류 null
     * @param dwellSec    LOITERING 의 머문 시간(payload dwell_sec, 초), 없거나 다른 종류면 null
     * @param arrivedVia  이 체류 시작(STARTED)으로 접힌 이동 멈춤(Transit SETTLED, {@link EventFolds}) — 없으면 null.
     *                    체류 끝(ENDED)은 같은 체류 STARTED 의 값을 물려받는다
     * @param foldedInto  이 항목을 접은 카드의 id — 이동 멈춤이면 체류 시작, 끝난 체류의 STARTED 면 그 ENDED. 없으면 null.
     *                    피드·사람별 목록에는 접힌 항목이 없으므로 단건 조회·검색 결과에서만 값이 있다
     * @param recording   체류 전체 영상(연속 녹화 조각) — LOITERING 이고 재생할 조각이 있을 때만, 아니면 null. posterUrl = 같은 체류
     *                    STARTED 의 클립 대표 프레임 링크(clip.keyframeUrl 과 같은 규칙) — STARTED·ENDED 카드가 같은 값
     * @param stayStart   체류 끝(ENDED)에만: 이 카드로 접힌 같은 체류의 STARTED(id·머물기 시작한 시각) — STARTED 가 없으면 null
     */
    public record EventResult(String eventId, String cameraId, String type, int typeCode, int classId,
                              Instant occurredAt, String description, String localId, String personName, Clip clip,
                              String snapshotUrl, boolean unread, List<Companion> companions, String phase,
                              Double dwellSec, ArrivedVia arrivedVia, String foldedInto, Recording recording,
                              StayStart stayStart) {

        /** 체류 단계·머문 시간만 바꾼 사본(검색이 episode 의 최신 값으로 맞출 때). */
        public EventResult withStay(String phase, Double dwellSec) {
            return new EventResult(eventId, cameraId, type, typeCode, classId, occurredAt, description, localId,
                    personName, clip, snapshotUrl, unread, companions, phase, dwellSec, arrivedVia, foldedInto, recording,
                    stayStart);
        }

        /**
         * 체류 전체 영상 재생 정보 + 포스터 링크.
         *
         * @param posterUrl 같은 체류 STARTED 이벤트의 클립 대표 프레임(시간 제한 링크, clip.keyframeUrl 과 같은 규칙). STARTED 가 없거나
         *                  대표 프레임이 없거나 서명 실패면 null
         */
        public record Recording(String hls, boolean live, double inSec, Double outSec, String posterUrl) {
        }

        /** 이 체류 끝으로 접힌 체류 시작 이벤트 — 화면의 "머물기 시작" 시각·시작 장면 열기용. */
        public record StayStart(String eventId, Instant occurredAt) {
        }

        /** 접힌 이동 멈춤 이벤트 — 화면의 "이동 후" 표시·그 이벤트 열기용. */
        public record ArrivedVia(String eventId, Instant occurredAt) {
        }

        /** @param eventTime 재생 시 이벤트 위치 = eventTime - startTime */
        /** @param playFromSec 재생 시작 위치(클립 시작으로부터 초, {@link ClipPlayStart}). 클립 길이 이상이면 null */
        public record Clip(String url, String contentType, Instant startTime, Instant eventTime, String keyframeUrl,
                           Double playFromSec) {
        }

        /**
         * @param localId    엣지가 보낸 id. 사람이 아니면 null
         * @param profileId  등록된 사람으로 풀렸으면 서버 프로필 id (삭제된 프로필이면 null)
         * @param personName 등록 이름, 모르면 null
         */
        public record Companion(int classId, String localId, String profileId, String personName) {
        }
    }
}
