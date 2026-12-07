package com.spatialcam.server.event;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import lombok.RequiredArgsConstructor;
import org.springframework.security.core.Authentication;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.spatialcam.server.auth.CurrentUser;
import com.spatialcam.server.common.InvalidRequestException;
import com.spatialcam.server.common.NotFoundException;

/**
 * 대시보드 이벤트 피드. USER 만, 내 카메라 것만. 이 클래스는 {@link EventFeedService} 만 안다.
 * <pre>
 *   GET  /api/events?limit=50&before=…&beforeId=…   최근 이벤트 (항목마다 unread)
 *   GET  /api/events?profileId=…&limit&before&beforeId   그 사람이 나온 이벤트만(주체·동반 대상 모두, 같은 모양). 남의 것·없음·삭제 404
 *   GET  /api/events/unread-count        {count} — 로그인 직후 배지
 *   GET  /api/events/{eventId}           이벤트 하나 (내 것만, 없으면 404)
 *   POST /api/events/seen {eventIds}     화면에 보여 준 항목들까지 읽음 (앞으로만) → 204
 *                         {lastEventId}  이전 계약(항목 1개) — 대시보드가 옮길 때까지 같이 받는다
 *   DELETE /api/events/{id}              이벤트 삭제 → 204 (이미 지운 것도 204, 남의 것·없음 404, 감지 종류는 아직 409)
 *   PATCH /api/events/{id}/tag {text}    설명 직접 수정(6-3 D) → 200 EventView. text 는 필수 문자열(되돌리기 없음). 남의 것·없음 404,
 *                                        text 키 없음·null·문자열 아닌 값·사람 첫 감지 등 렌더링 대상이 아닌 종류·빈 문장·200자 초과 400
 * </pre>
 * 읽음 지점은 사용자당 하나라 기기 간에 공유된다 (폰에서 본 알림은 노트북에서도 읽음).
 *
 * <p>더 보기: 마지막 항목의 occurredAt 을 before, eventId 를 beforeId 로 넘긴다 — (발생 시각, event_id) 복합 커서라 정렬
 * (wall_time desc, event_id desc)과 같은 순서로 이어지고, 같은 밀리초의 이벤트가 페이지 경계에 걸려도 빠지거나 겹치지 않는다.
 * 이전 계약(before 만)도 그대로 받는다 — 그때는 그 시각보다 이전 것만이라 경계 밀리초의 나머지가 건너뛰어질 수 있다(옮기기 전
 * 대시보드와 같은 동작). beforeId 만 오거나 빈 값이면 400. 응답 모양은 바뀌지 않았다(커서 두 값 모두 항목에 이미 있다).
 */
@RestController
@RequestMapping("/api/events")
@RequiredArgsConstructor
public class EventController {

    private final EventFeedService feed;
    private final EventTagService tags;
    private final EventDeletionService deletion;

    /**
     * @param playFromSec 클립을 열 때 재생을 시작할 위치(클립 시작으로부터 초, 소수). 그 이벤트의 PRE 시작점 — 보통 0.
     *                    클립 길이 이상이면 null(화면은 eventTime − startTime 으로 후퇴). 필드 추가만(하위 호환)
     */
    public record ClipView(String url, String contentType, Instant startTime, Instant eventTime, String keyframeUrl,
                           Double playFromSec) {
    }

    /**
     * 응답 JSON. 서비스 결과와 필드가 같아도 따로 둔다 — 대시보드와의 API 계약을 서비스 내부 변경과 분리.
     *
     * @param type     "FALL", "LOITERING", "TRANSIT", "UNKNOWN_DETECTED" (proto EventType 에서 EVENT_TYPE_ 을 뗀 이름).
     *                 서버가 모르는 종류는 "UNRECOGNIZED" (typeCode 로 숫자)
     * @param classId    주체의 COCO id (엣지 판정 대상: 0 사람, 15 고양이, 16 개). 이름표는 화면이 고른다 — companions 와 같은 규칙
     * @param clip       클립이 아직 안 왔으면 null. UNKNOWN_DETECTED 는 클립이 오지 않는다(대신 snapshotUrl)
     * @param snapshotUrl UNKNOWN_DETECTED 의 사람 사진 링크(시간 제한 — 만료되면 목록을 다시 받는다). 업로드 전·없음·다른 종류면 null
     * @param unread     아직 확인하지 않은 이벤트
     * @param companions 장면에 함께 있던 대상 (주체 제외, 엣지 순서). 없거나 구 엣지면 빈 배열 — null 은 아니다
     * @param phase      LOITERING 만 "STARTED" | "ENDED"(UNSPECIFIED·모르는 값은 STARTED), 다른 종류 null. 필드 추가만(12-04)
     * @param dwellSec   LOITERING 의 머문 시간(초, 엣지 dwell_sec), 없거나 다른 종류 null — 체류 끝의 "N분 머묾" 표시용
     * @param arrivedVia 같은 도착의 이동 멈춤(TRANSIT SETTLED)이 이 체류 시작(LOITERING STARTED)으로 접혔으면 {eventId, occurredAt},
     *                   아니면 null. 접힌 SETTLED 는 피드·사람별 목록·안 읽음 수에서 빠진다(12-04, 필드 추가만). 체류 끝(ENDED)은
     *                   같은 체류 STARTED 의 값을 물려받는다(12-07)
     * @param foldedInto 이 항목이 접힌 SETTLED 면 그것을 접은 STARTED 의 eventId, 끝난 체류의 STARTED 면 그 ENDED 의 eventId
     *                   (단건 조회·검색에서만 보인다), 아니면 null
     * @param recording  체류 전체 영상(LOITERING 이고 연속 녹화 조각이 있을 때만, 아니면 null): {hls, live, inSec, outSec}.
     *                   hls = 같은 출처 재생 목록(쿠키 인증, hls.js), inSec/outSec = 그 목록 시간축의 체류 시작·끝(초),
     *                   live(녹화 중)면 outSec null, posterUrl = 같은 체류 STARTED 의 대표 프레임 링크(없으면 null).
     *                   조각이 도착하면 event.updated
     * @param stayStart  체류 카드 합치기(12-07, 필드 추가만): 체류 끝(LOITERING ENDED)에만 {eventId, occurredAt} — 같은 카메라·같은
     *                   episode_id 의 체류 시작(STARTED). 그 STARTED 는 피드·사람별 목록·안 읽음 수에서 빠지고 이 카드 하나로 보인다
     *                   (단건 조회로는 계속 열린다). STARTED 가 없거나 episode_id 가 없는 옛 이벤트·다른 종류는 null
     */
    public record EventView(String eventId, String cameraId, String type, int typeCode, int classId, Instant occurredAt,
                            String description, String localId, String personName, ClipView clip, String snapshotUrl,
                            boolean unread, List<CompanionView> companions, String phase, Double dwellSec,
                            ArrivedViaView arrivedVia, String foldedInto, RecordingView recording,
                            StayStartView stayStart) {

        public static EventView from(EventFeedService.EventResult e) {
            EventFeedService.EventResult.Clip c = e.clip();
            return new EventView(e.eventId(), e.cameraId(), e.type(), e.typeCode(), e.classId(), e.occurredAt(),
                    e.description(), e.localId(), e.personName(),
                    c == null ? null : new ClipView(c.url(), c.contentType(), c.startTime(), c.eventTime(), c.keyframeUrl(),
                            c.playFromSec()),
                    e.snapshotUrl(), e.unread(),
                    e.companions().stream().map(m -> new CompanionView(m.classId(), m.localId(), m.profileId(),
                            m.personName())).toList(),
                    e.phase(), e.dwellSec(),
                    e.arrivedVia() == null ? null : new ArrivedViaView(e.arrivedVia().eventId(), e.arrivedVia().occurredAt()),
                    e.foldedInto(),
                    e.recording() == null ? null : new RecordingView(e.recording().hls(), e.recording().live(),
                            e.recording().inSec(), e.recording().outSec(), e.recording().posterUrl()),
                    e.stayStart() == null ? null : new StayStartView(e.stayStart().eventId(), e.stayStart().occurredAt()));
        }
    }

    /**
     * 체류 전체 영상 재생 정보.
     *
     * @param posterUrl 같은 체류 STARTED 이벤트의 클립 대표 프레임 링크(clip.keyframeUrl 과 같은 시간 제한 링크) — "자리 떠남"(ENDED)
     *                  카드처럼 자기 클립이 없는 항목의 썸네일·플레이어 포스터용(12-05 사용자 결정). 없으면 null. 필드 추가만
     */
    public record RecordingView(String hls, boolean live, double inSec, Double outSec, String posterUrl) {
    }

    /** 이 체류 끝으로 접힌 체류 시작(LOITERING STARTED) — occurredAt = 머물기 시작한 시각. */
    public record StayStartView(String eventId, Instant occurredAt) {
    }

    /** 접힌 이동 멈춤 이벤트(TRANSIT SETTLED). */
    public record ArrivedViaView(String eventId, Instant occurredAt) {
    }

    /**
     * 함께 있던 대상 1개. 사람 이름 규칙은 주체와 같다(발생 시각 기준, 사람 클래스만).
     *
     * @param classId    COCO id (엣지 판정 대상: 0 사람, 15 고양이, 16 개). 이름표는 화면이 고른다
     * @param localId    엣지가 보낸 id (unknown-N 등). 사람이 아니거나 미해석이면 null
     * @param profileId  등록된 사람으로 풀렸으면 그 서버 프로필 id, 아니면 null (삭제된 프로필도 null)
     * @param personName 등록 이름, 모르면 null
     */
    public record CompanionView(int classId, String localId, String profileId, String personName) {
    }

    public record UnreadCount(long count) {
    }

    /** 요청 본문의 키 — {"text": "새 설명"}. */
    static final String TAG_TEXT = "text";

    /**
     * 둘 중 하나 이상 (둘 다 오면 합친다).
     *
     * @param eventIds    화면에 실제로 보여 준 항목들의 id (1~200개). 읽음 지점은 이 중 서버가 가장 늦게 받은 것까지 간다
     * @param lastEventId 이전 계약 — 항목 1개
     */
    public record SeenRequest(String lastEventId, List<String> eventIds) {
    }

    /**
     * profileId 가 있으면 그 사람이 나온 이벤트만(주체든 동반 대상이든, 배회·낙상·이동) — 피드와 같은 항목 모양·순서·더 보기라
     * 화면이 같은 카드를 그대로 쓴다. 남의 프로필·없는 id·삭제된 프로필은 404(구분 없음), 빈 profileId 는 400.
     */
    @GetMapping
    public List<EventView> recent(Authentication auth,
                                  @RequestParam(defaultValue = "50") int limit,
                                  @RequestParam(required = false) Instant before,
                                  @RequestParam(required = false) String beforeId,
                                  @RequestParam(required = false) String profileId) {
        long owner = CurrentUser.id(auth);
        EventFeedStore.Cursor cursor = EventFeedStore.Cursor.of(before, beforeId);
        List<EventFeedService.EventResult> results = profileId == null
                ? feed.recent(owner, cursor, limit)
                : feed.recentWithPerson(owner, profileId, cursor, limit);
        return results.stream().map(EventView::from).toList();
    }

    @GetMapping("/unread-count")
    public UnreadCount unreadCount(Authentication auth) {
        return new UnreadCount(feed.unreadCount(CurrentUser.id(auth)));
    }

    /**
     * 이벤트 하나(피드 항목과 같은 모양) — 접힌 이동 멈춤(arrivedVia.eventId)을 열 때, event.updated 신호 뒤 그 항목만 다시 받을 때.
     * 내 카메라 것만: 없음·남의 것은 구분 없이 404(피드와 같은 소유 조건). 접힌 SETTLED 와 끝난 체류의 접힌 STARTED 도 열린다
     * (foldedInto 를 싣는다 — stayStart.eventId 로 시작 장면을 열 때).
     */
    @GetMapping("/{eventId}")
    public EventView one(Authentication auth, @PathVariable String eventId) {
        if (eventId.length() > EventFeedService.MAX_EVENT_ID_LENGTH) {
            throw new NotFoundException("event not found");
        }
        return feed.byIds(CurrentUser.id(auth), List.of(eventId)).stream().findFirst().map(EventView::from)
                .orElseThrow(() -> new NotFoundException("event not found"));
    }

    /**
     * 설명 수정 → 수정된 이벤트(같은 모양). 응답의 description 은 바로 새 문장이다(읽을 때 렌더링). 검색 문장은 워커가 곧 다시
     * 임베딩한다(커밋 뒤 깨움 — 그 사이 검색은 옛 벡터).
     */
    @PatchMapping("/{eventId}/tag")
    public EventView tag(Authentication auth, @PathVariable String eventId,
                         @RequestBody(required = false) Map<String, Object> body) {
        long owner = CurrentUser.id(auth);
        tags.setTag(owner, eventId, tagText(body));
        return feed.byIds(owner, List.of(eventId)).stream().findFirst().map(EventView::from)
                .orElseThrow(() -> new NotFoundException("event not found"));
    }

    /**
     * 본문은 {"text": "..."} 하나 — text 는 필수 문자열(정규화 뒤 1–200자, 서비스가 검사). 자동 설명으로 되돌리기는 없다(사용자 결정
     * 12-02): null·본문 없음·{}·키 오타({"txt": …})·문자열이 아닌 값(숫자·불리언·객체)은 모두 400 이고 수정본을 건드리지 않는다.
     * Map 으로 받아 키 유무와 값의 타입을 직접 본다(Jackson 의 문자열 강제 변환을 거치지 않게).
     */
    private static String tagText(Map<String, Object> body) {
        Object text = body == null ? null : body.get(TAG_TEXT);
        if (!(text instanceof String s)) {
            throw new InvalidRequestException("body must be {\"text\": \"...\"} with a string text");
        }
        return s;
    }

    /**
     * 이벤트 삭제(되돌릴 수 없다) → 204. 이미 지운 것도 204(멱등), 없는 id·남의 것은 구분 없이 404, id 가 너무 길면 400,
     * 지우는 사이 그 감지가 다른 사람에 합쳐졌으면 409(다시 시도). 체류 이벤트는 같은 체류의 시작·종료와 그 카드로 접혀 있던 도착이 함께
     * 지워진다 — 지워진 id 전부는 SSE {@code event.deleted} 로 알린다. 다른 이벤트와 같이 쓰는 영상은 남는다.
     */
    @DeleteMapping("/{eventId}")
    public ResponseEntity<Void> delete(Authentication auth, @PathVariable String eventId) {
        if (eventId.length() > EventFeedService.MAX_EVENT_ID_LENGTH) {
            throw new InvalidRequestException("event id is too long");
        }
        deletion.delete(CurrentUser.id(auth), eventId);
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/seen")
    public ResponseEntity<Void> seen(Authentication auth, @RequestBody SeenRequest req) {
        feed.markSeen(CurrentUser.id(auth), req == null ? null : req.lastEventId(), req == null ? null : req.eventIds());
        return ResponseEntity.noContent().build();
    }
}
