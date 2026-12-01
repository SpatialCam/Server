package com.spatialcam.server.event;

import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.spatialcam.edge.event.v1.EventType;
import com.spatialcam.server.common.InvalidRequestException;
import com.spatialcam.server.common.NotFoundException;
import com.spatialcam.server.common.TextNormalizer;
import com.spatialcam.server.search.EventIndexStore;

import lombok.RequiredArgsConstructor;

/**
 * 이벤트 설명 직접 수정(SRS 2.3 "태그 직접 수정", rag_design 9.2 — 6-3 D).
 *
 * <ul>
 *   <li><b>격리</b>: 내 카메라의 이벤트만. 남의 것·없는 것은 구분 없이 404.</li>
 *   <li><b>대상</b>: 문장으로 렌더링하는 종류(배회·낙상·이동)만 — 사람 첫 감지는 고정 문구라 400.</li>
 *   <li><b>검증</b>: 검색어·이름과 같은 정규화({@link TextNormalizer}) 뒤 1–{@value #MAX_LENGTH} code point. 오류 메시지에 원문을
 *       넣지 않는다.</li>
 *   <li><b>같은 트랜잭션</b>: 수정본 쓰기 + 장부 한 문장({@link EventIndexStore#tagEdited} — text 무효화, 세대 +1, 실패 횟수 0).
 *       세대 번호 덕분에 렌더링 중이던 워커가 옛 문장으로 "인덱싱됨" 을 덮어쓰지 못한다. 포기한 이벤트도 다시 인덱싱된다.
 *       커밋 뒤 {@link EventTagEdited} 로 워커를 깨우고, 주인의 다른 기기에 SSE event.updated 가 간다(롤백되면 둘 다 없음).</li>
 *   <li><b>바뀐 게 없으면 no-op</b>: 같은 문장(정규화 뒤)을 다시 저장하거나 수정본이 없는데 되돌리면 응답은 같고(200) 장부·이벤트·
 *       감사 로그는 없다 — 연타가 재색인·SSE 재조회를 부르지 않게.</li>
 *   <li><b>감사 로그</b>: event_id·사용자 id·설정/되돌리기만 — 문장 원문은 남기지 않는다(이름이 들어갈 수 있다).</li>
 * </ul>
 */
@Service
@RequiredArgsConstructor
public class EventTagService {

    private static final Logger log = LoggerFactory.getLogger(EventTagService.class);

    static final int MAX_LENGTH = 200;
    private static final Set<Integer> TAGGABLE = Set.of(EventType.EVENT_TYPE_LOITERING_VALUE,
            EventType.EVENT_TYPE_FALL_VALUE, EventType.EVENT_TYPE_TRANSIT_VALUE);

    private final JdbcClient jdbc;
    private final EventIndexStore ledger;
    private final ApplicationEventPublisher events;

    /**
     * @param text 새 설명. null 이면 되돌리기(수정본 삭제 → 템플릿 문장)
     * @throws NotFoundException       내 카메라의 이벤트가 아님(없음 포함) → 404
     * @throws InvalidRequestException 렌더링 대상이 아닌 종류, 정규화 뒤 비었거나 {@value #MAX_LENGTH}자 초과 → 400
     */
    @Transactional
    public void setTag(long ownerId, String eventId, String text) {
        String clean = text == null ? null : valid(text);
        Owned event = jdbc.sql("""
                        select e.type, e.camera_id from events e
                        join cameras c on c.camera_id = e.camera_id
                        where e.event_id = :id and c.owner_id = :owner
                        """)
                .param("id", eventId).param("owner", ownerId)
                .query((rs, n) -> new Owned(rs.getInt("type"), rs.getString("camera_id"))).optional()
                .orElseThrow(() -> new NotFoundException("event not found"));
        if (!TAGGABLE.contains(event.type())) {
            throw new InvalidRequestException("only loitering, fall and transit events have an editable description");
        }
        // 바뀐 게 없으면(같은 문장 다시 저장 / 수정본이 없는데 되돌리기) 영향 행 0 → 장부·깨우기·SSE·감사 로그를 건너뛴다(검토 nit,
        // 중복 요청 계획 B1). 판정이 쓰기 문장 안에 있어 같은 문장 두 요청이 동시에 와도 하나만 1행이다
        int changed;
        if (clean == null) {
            changed = jdbc.sql("delete from event_tag_overrides where event_id = :id").param("id", eventId).update();
        } else {
            changed = jdbc.sql("""
                            insert into event_tag_overrides (event_id, text) values (:id, :text)
                            on conflict (event_id) do update set text = excluded.text, updated_at = now()
                            where event_tag_overrides.text is distinct from excluded.text
                            """)
                    .param("id", eventId).param("text", clean).update();
        }
        if (changed == 0) {
            return;
        }
        ledger.tagEdited(eventId);
        events.publishEvent(new EventTagEdited(eventId, event.cameraId()));
        log.info("event tag {} for event {} by user {}", clean == null ? "reverted" : "set", eventId, ownerId);
    }

    private record Owned(int type, String cameraId) {
    }

    private static String valid(String text) {
        String clean = TextNormalizer.normalize(text).strip();
        if (clean.isEmpty()) {
            throw new InvalidRequestException("text must not be blank (send null to revert)");
        }
        if (clean.codePointCount(0, clean.length()) > MAX_LENGTH) {
            throw new InvalidRequestException("text must be at most " + MAX_LENGTH + " characters");
        }
        return clean;
    }
}
