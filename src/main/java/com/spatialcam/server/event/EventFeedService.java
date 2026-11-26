package com.spatialcam.server.event;

import java.time.Instant;
import java.util.List;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.spatialcam.edge.event.v1.EventType;
import com.spatialcam.server.common.InvalidRequestException;
import com.spatialcam.server.common.NotFoundException;
import com.spatialcam.server.storage.ObjectStorage;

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
    private static final String TYPE_PREFIX = "EVENT_TYPE_";

    private final EventFeedStore store;
    private final ObjectStorage storage;

    @Transactional(readOnly = true)
    public List<EventResult> recent(long ownerId, Instant before, int limit) {
        int bounded = Math.max(1, Math.min(limit, MAX_LIMIT));
        return store.recent(ownerId, before, bounded).stream().map(this::toResult).toList();
    }

    @Transactional(readOnly = true)
    public long unreadCount(long ownerId) {
        return store.unreadCount(ownerId);
    }

    /**
     * "여기까지 봤다" — 클라이언트가 화면에 보여 준 가장 최신 항목의 id. 서버 현재 시각을 쓰지 않는 이유는 V7 주석.
     *
     * @throws NotFoundException 없는 이벤트이거나 남의 이벤트 (→ 404, 구분 없음)
     */
    @Transactional
    public void markSeen(long ownerId, String lastEventId) {
        if (lastEventId == null || lastEventId.isBlank()) {
            throw new InvalidRequestException("lastEventId is required");
        }
        if (!store.markSeen(ownerId, lastEventId)) {
            throw new NotFoundException("event not found: " + lastEventId);
        }
    }

    private EventResult toResult(EventFeedStore.FeedRow r) {
        EventResult.Clip clip = r.clipKey() == null ? null : new EventResult.Clip(
                storage.downloadUrl(r.clipKey()), r.clipContentType(), r.clipStartTime(), r.clipEventTime(),
                r.keyframeKey() == null ? null : storage.downloadUrl(r.keyframeKey()));
        return new EventResult(r.eventId(), r.cameraId(), typeName(r.type()), r.type(), r.occurredAt(),
                r.semanticTag(), r.localId(), r.personName(), clip, r.unread());
    }

    /**
     * 화면용 종류 이름 ("FALL_DETECTED" 등). 서버가 모르는 값(엣지가 먼저 추가한 종류)은 "UNRECOGNIZED" — 숫자는 typeCode 로
     * 함께 준다(4a 의 forward-compat: 모르는 종류도 저장·표시는 한다).
     */
    public static String typeName(int code) {
        EventType t = EventType.forNumber(code);
        return t == null ? "UNRECOGNIZED" : t.name().replaceFirst("^" + TYPE_PREFIX, "");
    }

    /**
     * 서비스 결과 (오브젝트 키 대신 링크).
     *
     * @param description 엣지의 상황 설명 문장 (semantic_tag)
     * @param localId     엣지가 보낸 사람 id (unknown-N 등) — 이름이 없을 때 표시용
     * @param personName  등록된 이름, 모르면 null
     * @param clip        클립이 아직 안 왔으면 null (도착하면 event.updated 신호)
     * @param unread      읽음 지점 이후에 서버가 받은 이벤트
     */
    public record EventResult(String eventId, String cameraId, String type, int typeCode, Instant occurredAt,
                              String description, String localId, String personName, Clip clip, boolean unread) {

        /** @param eventTime 재생 시 이벤트 위치 = eventTime - startTime */
        public record Clip(String url, String contentType, Instant startTime, Instant eventTime, String keyframeUrl) {
        }
    }
}
