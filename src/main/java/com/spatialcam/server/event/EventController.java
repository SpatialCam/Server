package com.spatialcam.server.event;

import java.time.Instant;
import java.util.List;

import lombok.RequiredArgsConstructor;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.spatialcam.server.auth.CurrentUser;

/**
 * GET /api/events?limit=50&before=2026-11-25T09:00:00Z — 내 카메라의 최근 이벤트 (대시보드 피드). USER 만.
 * 이 클래스는 {@link EventFeedService} 만 안다.
 *
 * <p>더 보기: 마지막 항목의 occurredAt 을 before 로 넘긴다. 한계(정직하게): 같은 밀리초에 여러 이벤트가 있고 그 경계에서
 * 페이지가 끊기면 경계의 나머지가 건너뛰어질 수 있다 — 피드 규모에서는 드물어 (시각, id) 복합 커서는 두지 않았다.
 */
@RestController
@RequestMapping("/api/events")
@RequiredArgsConstructor
public class EventController {

    private final EventFeedService feed;

    public record ClipView(String url, String contentType, Instant startTime, Instant eventTime, String keyframeUrl) {
    }

    /**
     * 응답 JSON. 서비스 결과와 필드가 같아도 따로 둔다 — 대시보드와의 API 계약을 서비스 내부 변경과 분리.
     *
     * @param type     "FALL_DETECTED" 등. 서버가 모르는 종류는 "UNRECOGNIZED" (typeCode 로 숫자)
     * @param clip     클립이 아직 안 왔으면 null
     */
    public record EventView(String eventId, String cameraId, String type, int typeCode, Instant occurredAt,
                            String description, String localId, String personName, ClipView clip) {

        static EventView from(EventFeedService.EventResult e) {
            EventFeedService.EventResult.Clip c = e.clip();
            return new EventView(e.eventId(), e.cameraId(), e.type(), e.typeCode(), e.occurredAt(), e.description(),
                    e.localId(), e.personName(),
                    c == null ? null : new ClipView(c.url(), c.contentType(), c.startTime(), c.eventTime(), c.keyframeUrl()));
        }
    }

    @GetMapping
    public List<EventView> recent(Authentication auth,
                                  @RequestParam(defaultValue = "50") int limit,
                                  @RequestParam(required = false) Instant before) {
        return feed.recent(CurrentUser.id(auth), before, limit).stream().map(EventView::from).toList();
    }
}
