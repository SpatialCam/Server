package com.spatialcam.server.event;

import java.util.List;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import com.spatialcam.edge.event.v1.EventType;
import com.spatialcam.server.common.InvalidRequestException;
import com.spatialcam.server.common.NotFoundException;
import com.spatialcam.server.common.TextNormalizer;
import com.spatialcam.server.search.EventIndexStore;
import com.spatialcam.server.search.QueryParser;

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
 *       감사 로그는 없다 — 연타가 재색인·SSE 재조회를 부르지 않게. 그래서 인덱싱을 포기한 이벤트에 <b>같은</b> 문장을 다시
 *       저장해도 되살아나지 않는다(재검토 N-5) — 다른 문장으로 고치거나 되돌리면 되살아난다.</li>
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

    /**
     * 프로필 삭제 때(검토 S-3): 그 카메라의 직접 고친 설명 중 지운 사람의 이름이 든 것을 지워 자동 문장으로 되돌린다. 자동 문장은
     * 프로필 version 이 올라 재렌더링되면서 이미 이름이 빠지므로, 되돌리면 피드·검색 벡터 모두에서 이름이 사라진다.
     *
     * <ul>
     *   <li>호출자(ProfileService.delete)의 트랜잭션 안에서, 이름은 삭제 전에 읽은 것. 되돌린 이벤트마다 {@link #setTag} 와 같은
     *       장부 한 문장 + {@link EventTagEdited}(커밋 뒤 워커·SSE). 삭제가 롤백되면 모두 롤백.</li>
     *   <li>범위는 참여자 기록과 관계없이 <b>그 카메라의 모든 수정본</b> — 사용자는 그 사람이 찍히지 않은 이벤트에도 이름을 쓸 수
     *       있다. 수정본은 사람이 쓴 것이라 수가 적다.</li>
     *   <li>판정은 검색의 이름 규칙({@link QueryParser#mentions}) — 조사가 붙은 형태는 잡고, 별명·오타·띄어쓰기 변형은 못 잡는다
     *       (한계, 문서화). 이름이 보통 낱말과 같으면 그 낱말이 든 수정본도 되돌린다 — 개인정보 쪽으로 기우는 오탐.</li>
     *   <li>같은 카메라에 같은 이름(대소문자 무시)의 살아 있는 프로필이 남아 있으면 건너뛴다 — 그 이름은 지워진 정보가 아니고,
     *       수정본이 남은 사람을 가리킬 수 있다.</li>
     *   <li>감사 로그는 event_id 만(문장·이름 없음).</li>
     * </ul>
     *
     * @return 되돌린 수정본 수
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public int revertOverridesNaming(String cameraId, String deletedName) {
        if (deletedName == null || TextNormalizer.normalize(deletedName).isBlank()) {
            return 0;
        }
        boolean stillRegistered = jdbc.sql("""
                        select exists(select 1 from profiles
                                      where camera_id = :camera and not deleted and lower(name) = lower(:name))
                        """)
                .param("camera", cameraId).param("name", deletedName).query(Boolean.class).single();
        if (stillRegistered) {
            return 0;
        }
        List<TagOverride> overrides = jdbc.sql("""
                        select o.event_id, o.text from event_tag_overrides o
                        join events e on e.event_id = o.event_id
                        where e.camera_id = :camera
                        order by o.event_id
                        for update of o
                        """)
                .param("camera", cameraId)
                .query((rs, n) -> new TagOverride(rs.getString("event_id"), rs.getString("text"))).list();
        int reverted = 0;
        for (TagOverride o : overrides) {
            if (!QueryParser.mentions(o.text(), deletedName)) {
                continue;
            }
            jdbc.sql("delete from event_tag_overrides where event_id = :id").param("id", o.eventId()).update();
            ledger.tagEdited(o.eventId());
            events.publishEvent(new EventTagEdited(o.eventId(), cameraId));
            log.info("event tag reverted for event {} (named a deleted profile)", o.eventId());
            reverted++;
        }
        return reverted;
    }

    private record TagOverride(String eventId, String text) {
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
