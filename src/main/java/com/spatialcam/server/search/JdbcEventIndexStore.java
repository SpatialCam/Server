package com.spatialcam.server.search;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Objects;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import lombok.RequiredArgsConstructor;

import com.spatialcam.server.clip.ClipLinks;

/**
 * Postgres 구현. 쓰기는 모두 한 문장(auto-commit) — {@code insert … select … where exists(events) on conflict do update}.
 * 이벤트가 사라졌으면(삭제 → 장부 행도 cascade) 아무 행도 넣지 않아 FK 오류 없이 false 를 돌려준다.
 * 호출 계약(단일 스레드 워커, 기록 순서, 오류 내용)은 {@link EventIndexStore} 참고.
 */
@Repository
@RequiredArgsConstructor
public class JdbcEventIndexStore implements EventIndexStore {

    /** last_error 최대 길이 — 스택 트레이스·응답 본문 전체가 장부에 쌓이지 않게. */
    static final int MAX_ERROR_LENGTH = 500;

    /**
     * 접기 키(rag_design 4절): Loitering 이면 payload 의 episode_id(STARTED·ENDED 를 묶음), 아니면(또는 구 엣지라 비었으면)
     * event_id. 인덱싱 payload 와 필터만 질의(검색)가 같은 식을 쓴다. 별칭 e = events.
     */
    static final String EPISODE_KEY = "case when e.type = 1 and coalesce(e.payload ->> 'episode_id', '') <> ''"
            + " then e.payload ->> 'episode_id' else e.event_id end";

    /**
     * events 에서 출발한다: 장부 행이 없는 이벤트(x.event_id is null)도 대상이어야 하기 때문이다(V10 주석 — backfill 없음).
     * 클립(대표 프레임)은 메타보다 먼저 와도 되므로 clips 와는 left join — 이미지 작업은 keyframe_key 가 있을 때만.
     *   클립은 {@link ClipLinks} 로 고른다(자기 클립, 없으면 연결된 클립 — V17). 연결된 이벤트는 keyframe_key 가 null 이라
     *   아래 "대표 프레임 없는 클립" 경로로 keyframe-absent 기록이 되고, 클립 재전송(updated_at 변경) 때 다시 나온다.
     * 숫자 1·2·3 = proto EventType LOITERING / FALL / TRANSIT (UNKNOWN_DETECTED·모르는 값은 렌더링할 의미가 없다, 4절).
     * point_exists: text 와 image 중 먼저 성공한 쪽이 upsert 로 포인트를 만든다 → 어느 쪽이든 기록이 있으면 포인트가 있다.
     *   (text_hash 만 보면 image 가 먼저 만든 포인트를 text 가 upsert 로 통째로 덮어 frame 벡터를 잃는다.)
     * text·image 할 일은 <b>각자의 실패 상태</b>로 판정한다(V13): text = attempts·next_attempt_at, image = image_attempts·
     *   image_next_attempt_at·image_skipped. 한쪽의 backoff·포기가 다른 쪽을 막지 않는다 — 깨진 대표 프레임이 텍스트 재렌더링을 막지 않게.
     * 클립은 왔는데 대표 프레임이 없는 이벤트(엣지 설계상 늦은 이벤트 — ENDED·퇴장 등, 엣지 d975b62)도 이미지 할 일로 한 번 낸다 —
     *   워커가 "keyframe-absent" skip 으로 기록해 "이미지 대기" 로 영영 남지 않게(12-03 사용자 승인). 그 판(clips.updated_at)을
     *   image_source_at 에 남기므로 다시 나오지 않고, 클립이 대표 프레임과 함께 재전송되면 updated_at 이 바뀌어 위 규칙으로 다시 할 일이
     *   된다. 클립이 아직 없는 이벤트는 내지 않는다(곧 올 수 있다).
     * 대표 프레임이 바뀌었으면(clips.updated_at ≠ image_source_at — 클립 재전송) 이미지 상태(인덱싱됨·skip·실패·포기)는 옛 프레임의
     *   것이라 무시하고 다시 할 일로 낸다(그때 image_attempts 는 0 으로 읽는다).
     * 템플릿 변경 재렌더링(6-3 E, V15): 기록된 text_render_version 이 현재 RENDER_VERSION 과 다르면 텍스트 할 일. hash 가
     *   RENDER_VERSION 을 포함하므로 버전이 바뀌면 모든 문장의 hash 가 달라져 <b>전부 재임베딩</b>된다(이름 변경과 달리 "기록만" 경로가
     *   없다 — 템플릿 변경의 의도된 1회 비용).
     * 이름 변경 재렌더링(6-3 C): 그 카메라의 프로필 version(등록·이름 변경·연결·삭제마다 +1)이 기록된 text_profile_version 과
     *   다르면 텍스트 할 일이다("<" 가 아니라 다름 — 카메라를 지웠다 다시 등록해 version 이 처음부터 다시 세어져도 다시 렌더링된다) — 워커가 다시 렌더링해 문장이 같으면 version 만 기록하고(Qdrant 호출 없음), 다르면 재임베딩한다.
     * text·image 할 일은 <b>각자의 limit</b> 으로 가져와 합친다(union) — 재구축 때 텍스트 처리량이 이미지 상한에 묶이지 않고,
     *   이미지만 남은 이벤트가 텍스트 배치 자리를 차지하지 않는다.
     */
    private static final String DUE = """
            with d as (
                select e.event_id, e.camera_id, e.type, e.class_id, e.wall_time,
                       %s as episode_key,
                       ((x.text_indexed_at is null or x.text_profile_version is distinct from coalesce(v.version, 0)
                         or x.text_render_version is distinct from :renderVersion)
                        and coalesce(x.attempts, 0) < :maxAttempts
                        and (x.next_attempt_at is null or x.next_attempt_at <= :now)) as needs_text,
                       (:withImage and c.event_id is not null
                        and ((c.keyframe_key is not null
                              and (x.image_source_at is distinct from c.updated_at
                                   or (x.image_indexed_at is null and x.image_skipped is null
                                       and x.image_attempts < :maxAttempts
                                       and (x.image_next_attempt_at is null or x.image_next_attempt_at <= :now))))
                             or (c.keyframe_key is null
                                 and x.image_source_at is distinct from c.updated_at))) as needs_image,
                       (x.text_hash is not null or x.image_indexed_at is not null) as point_exists,
                       (x.image_indexed_at is not null) as image_indexed,
                       x.text_hash, x.text_model, coalesce(x.text_generation, 0) as text_generation, c.keyframe_key,
                       c.updated_at as keyframe_at,
                       coalesce(x.attempts, 0) as attempts,
                       case when x.image_source_at is distinct from c.updated_at then 0
                            else coalesce(x.image_attempts, 0) end as image_attempts,
                       e.box_x, e.box_y, e.box_w, e.box_h,
                       coalesce(e.frame_width, 0) as frame_width, coalesce(e.frame_height, 0) as frame_height,
                       e.payload ->> 'phase' as phase, e.payload ->> 'end' as transit_end
                from events e
                left join event_index x on x.event_id = e.event_id
                %s
                left join camera_profile_versions v on v.camera_id = e.camera_id
                where e.type in (1, 2, 3)
            )
            (select * from d where d.needs_text order by d.wall_time desc, d.event_id desc limit :textLimit)
            union
            (select * from d where d.needs_image order by d.wall_time desc, d.event_id desc limit :imageLimit)
            order by wall_time desc, event_id desc
            """.formatted(EPISODE_KEY, ClipLinks.leftJoin("c", "e.event_id", "e.camera_id", "e.wall_time"));

    /**
     * 세대가 같을 때만 갱신(on conflict … where) — 렌더링 중 태그가 바뀌었으면 0행 → false. text_profile_version 은 그대로 덮어쓴다
     * (greatest 가 아님): 장부 쓰기는 단일 워커 스레드뿐이라(EventIndexStore 계약) 더 새 version 을 옛 값이 덮는 경쟁이 없다.
     */
    private static final String MARK_TEXT = """
            insert into event_index (event_id, text_hash, text_profile_version, text_model, text_indexed_at, text_generation,
                                     text_render_version)
            select :eventId, :hash, :version, :model, :at, :generation, :renderVersion
            where exists (select 1 from events where event_id = :eventId)
            on conflict (event_id) do update set
                text_hash            = excluded.text_hash,
                text_profile_version = excluded.text_profile_version,
                text_model           = excluded.text_model,
                text_indexed_at      = excluded.text_indexed_at,
                text_render_version  = excluded.text_render_version,
                attempts             = 0,
                next_attempt_at      = null,
                last_error           = case when event_index.image_attempts = 0 then null else event_index.last_error end
            where event_index.text_generation = excluded.text_generation
            """;

    /**
     * 이미지 상태가 가리키는 대표 프레임의 판 — 워커가 due 에서 읽은 값(없으면 지금 그 이벤트의 클립 값, due 와 같은 {@link ClipLinks}
     * 규칙 — 연결된 클립이면 그 클립 행의 updated_at).
     */
    private static final String SOURCE = """
            coalesce(:source, (select c.updated_at from events e
                               %s
                               where e.event_id = :eventId))""".formatted(
                    ClipLinks.leftJoin("c", "e.event_id", "e.camera_id", "e.wall_time"));

    private static final String MARK_IMAGE = """
            insert into event_index (event_id, image_model, image_indexed_at, image_source_at)
            select :eventId, :model, :at, %s
            where exists (select 1 from events where event_id = :eventId)
            on conflict (event_id) do update set
                image_model           = excluded.image_model,
                image_indexed_at      = excluded.image_indexed_at,
                image_source_at       = excluded.image_source_at,
                image_attempts        = 0,
                image_next_attempt_at = null,
                image_skipped         = null,
                last_error            = case when event_index.attempts = 0 then null else event_index.last_error end
            """.formatted(SOURCE);

    /**
     * 대표 프레임이 바뀐 뒤의 첫 실패면 횟수를 1 부터 다시 센다(옛 프레임의 실패는 근거가 아니다). 이미지 실패·skip 은 옛 프레임의
     * 인덱싱 기록도 지운다 — 바뀐 프레임을 시도했다는 것은 기록된 이미지가 이미 옛것이라는 뜻(CHECK: indexed ⇒ model 을 함께).
     */
    private static final String IMAGE_FAILURE = """
            insert into event_index (event_id, image_attempts, image_next_attempt_at, image_source_at, last_error)
            select :eventId, 1, :next, %s, :error
            where exists (select 1 from events where event_id = :eventId)
            on conflict (event_id) do update set
                image_attempts        = case when event_index.image_source_at is distinct from excluded.image_source_at
                                             then 1 else event_index.image_attempts + 1 end,
                image_next_attempt_at = excluded.image_next_attempt_at,
                image_source_at       = excluded.image_source_at,
                image_indexed_at      = null,
                image_model           = null,
                image_skipped         = null,
                last_error            = excluded.last_error
            """.formatted(SOURCE);

    /** skip 은 확정 — 이미지 실패 상태를 지우고, 텍스트가 실패 중이 아니면 last_error 도 지운다(N1). */
    private static final String IMAGE_SKIP = """
            insert into event_index (event_id, image_skipped, image_source_at)
            select :eventId, :reason, %s
            where exists (select 1 from events where event_id = :eventId)
            on conflict (event_id) do update set
                image_skipped         = excluded.image_skipped,
                image_source_at       = excluded.image_source_at,
                image_attempts        = 0,
                image_next_attempt_at = null,
                image_indexed_at      = null,
                image_model           = null,
                last_error            = case when event_index.attempts = 0 then null else event_index.last_error end
            """.formatted(SOURCE);

    /**
     * text 실패 기록 3종(FAILURE·GIVE_UP_TEXT·POSTPONE_TEXT)의 세대 guard(6-3 D 검토 S-2): 그 실패를 낸 문장의 세대일 때만 기록한다 —
     * 실패를 처리하는 사이 태그가 바뀌었으면 옛 문장의 실패가 새 문장의 attempts·backoff 를 덮지 않게(0행 → false). 행이 없으면
     * 세대 0 이므로 기대 세대가 0 일 때만 insert 가 의미가 있다(그 사이 태그 수정이 행을 만들었으면 conflict → guard 에서 걸린다).
     * guard 를 끄는 값은 없다(재검토 N-1) — 워커는 항상 실패한 문장의 세대를 넘긴다.
     */
    private static final String TEXT_GENERATION_GUARD = " where event_index.text_generation = :generation";

    /** {@link EventIndexStore#invalidateTextBeforeWrite} — hash 가 있을 때만(없으면 할 일 없음), 같은 세대일 때만. */
    private static final String INVALIDATE_TEXT = """
            update event_index set text_indexed_at = null, text_hash = null
            where event_id = :eventId and text_generation = :generation and text_hash is not null
            """;

    private static final String FAILURE = """
            insert into event_index (event_id, attempts, next_attempt_at, last_error)
            select :eventId, 1, :next, :error
            where exists (select 1 from events where event_id = :eventId)
            on conflict (event_id) do update set
                attempts        = event_index.attempts + 1,
                next_attempt_at = excluded.next_attempt_at,
                last_error      = excluded.last_error
            """ + TEXT_GENERATION_GUARD;

    /** text·image 기록을 같이 비운다 — CHECK(인덱싱됨 ⇒ hash/version/model)를 지키도록 indexed_at 과 근거 컬럼을 함께. */
    private static final String RESET = """
            update event_index set
                text_hash            = null,
                text_profile_version = null,
                text_model           = null,
                text_indexed_at      = null,
                text_render_version  = null,
                image_model          = null,
                image_indexed_at     = null,
                attempts             = 0,
                next_attempt_at      = null,
                image_attempts       = 0,
                image_next_attempt_at = null,
                image_skipped        = null,
                image_source_at      = null,
                last_error           = null
            """;

    private static final String RESET_POINT = RESET + " where event_id = :eventId";

    private static final String GIVE_UP_TEXT = """
            insert into event_index (event_id, attempts, next_attempt_at, last_error)
            select :eventId, 1, :next, :error
            where exists (select 1 from events where event_id = :eventId)
            on conflict (event_id) do update set
                attempts             = event_index.attempts + 1,
                next_attempt_at      = excluded.next_attempt_at,
                last_error           = excluded.last_error,
                text_hash            = null,
                text_profile_version = null,
                text_model           = null,
                text_indexed_at      = null,
                text_render_version  = null
            """ + TEXT_GENERATION_GUARD;

    /**
     * 6-3 태그 수정 계약(EventIndexStore 클래스 설명). <b>text_hash 도 비운다</b>(6-3 D 검토 M-1, ABA): hash 를 남기면 워커가 새 문장
     * B 를 Qdrant 에 쓴 뒤 장부 기록 전에 A 로 되돌린 경우(또는 Qdrant timeout 뒤 backoff, C→B→C), 다음 사이클이 "hash == H(A)" 로
     * 재임베딩을 건너뛰어 description 은 A 인데 벡터는 B 로 굳는다. hash 를 비우면 다음 사이클은 반드시 다시 임베딩한다.
     * 포인트 존재 판단(text_hash ∨ image_indexed_at)에서 text 쪽이 빠지므로 이미지가 없으면 upsert 로 포인트를 다시 쓴다 — 그 포인트에는
     * text 벡터뿐이라 잃는 것이 없다. CHECK(인덱싱됨 ⇒ hash·version·model)는 text_indexed_at 을 함께 비우므로 지켜진다.
     */
    private static final String TAG_EDITED = """
            insert into event_index (event_id, text_generation)
            select :eventId, 1
            where exists (select 1 from events where event_id = :eventId)
            on conflict (event_id) do update set
                text_indexed_at = null,
                text_hash       = null,
                text_generation = event_index.text_generation + 1,
                attempts        = 0,
                next_attempt_at = null
            """;

    private static final String POSTPONE_TEXT = """
            insert into event_index (event_id, next_attempt_at, last_error)
            select :eventId, :next, :error
            where exists (select 1 from events where event_id = :eventId)
            on conflict (event_id) do update set
                next_attempt_at = excluded.next_attempt_at,
                last_error      = excluded.last_error
            """ + TEXT_GENERATION_GUARD;

    private final JdbcClient jdbc;

    @Override
    public List<Task> due(Instant now, int textLimit, int imageLimit, int maxAttempts, boolean withImage) {
        return jdbc.sql(DUE)
                .param("now", timestamp(Objects.requireNonNull(now, "now")), Types.TIMESTAMP_WITH_TIMEZONE)
                .param("textLimit", textLimit)
                .param("imageLimit", withImage ? imageLimit : 0)
                .param("maxAttempts", maxAttempts)
                .param("withImage", withImage)
                .param("renderVersion", KoreanSentenceRenderer.RENDER_VERSION)
                .query((rs, n) -> new Task(
                        rs.getString("event_id"),
                        rs.getString("camera_id"),
                        rs.getInt("type"),
                        rs.getInt("class_id"),
                        rs.getString("episode_key"),
                        instant(rs, "wall_time"),
                        rs.getBoolean("needs_text"),
                        rs.getBoolean("needs_image"),
                        rs.getBoolean("point_exists"),
                        rs.getString("text_hash"),
                        rs.getString("text_model"),
                        rs.getLong("text_generation"),
                        rs.getString("keyframe_key"),
                        rs.getInt("attempts"),
                        rs.getInt("image_attempts"),
                        box(rs),
                        rs.getInt("frame_width"),
                        rs.getInt("frame_height"),
                        rs.getString("phase"),
                        rs.getString("transit_end"),
                        instant(rs, "keyframe_at"),
                        rs.getBoolean("image_indexed")))
                .list();
    }

    @Override
    public boolean markTextIndexed(String eventId, String textHash, long profileVersion, String textModel,
                                   long expectedGeneration, Instant at) {
        return jdbc.sql(MARK_TEXT)
                .param("eventId", Objects.requireNonNull(eventId, "eventId"))
                .param("hash", Objects.requireNonNull(textHash, "textHash"))
                .param("version", profileVersion)
                .param("model", Objects.requireNonNull(textModel, "textModel"))
                .param("generation", expectedGeneration)
                .param("renderVersion", KoreanSentenceRenderer.RENDER_VERSION)
                .param("at", timestamp(Objects.requireNonNull(at, "at")), Types.TIMESTAMP_WITH_TIMEZONE)
                .update() == 1;
    }

    @Override
    public boolean markImageIndexed(String eventId, String imageModel, Instant keyframeAt, Instant at) {
        return jdbc.sql(MARK_IMAGE)
                .param("eventId", Objects.requireNonNull(eventId, "eventId"))
                .param("model", Objects.requireNonNull(imageModel, "imageModel"))
                .param("source", keyframeAt == null ? null : timestamp(keyframeAt), Types.TIMESTAMP_WITH_TIMEZONE)
                .param("at", timestamp(Objects.requireNonNull(at, "at")), Types.TIMESTAMP_WITH_TIMEZONE)
                .update() == 1;
    }

    @Override
    public boolean recordFailure(String eventId, String error, Instant nextAttemptAt, long expectedGeneration) {
        return failureLike(FAILURE, eventId, error, nextAttemptAt, expectedGeneration);
    }

    @Override
    public boolean recordImageFailure(String eventId, String error, Instant keyframeAt, Instant nextAttemptAt) {
        return jdbc.sql(IMAGE_FAILURE)
                .param("eventId", Objects.requireNonNull(eventId, "eventId"))
                .param("source", keyframeAt == null ? null : timestamp(keyframeAt), Types.TIMESTAMP_WITH_TIMEZONE)
                .param("next", timestamp(Objects.requireNonNull(nextAttemptAt, "nextAttemptAt")),
                        Types.TIMESTAMP_WITH_TIMEZONE)
                .param("error", sanitize(error), Types.VARCHAR)
                .update() == 1;
    }

    @Override
    public boolean markImageSkipped(String eventId, String reason, Instant keyframeAt) {
        return jdbc.sql(IMAGE_SKIP)
                .param("eventId", Objects.requireNonNull(eventId, "eventId"))
                .param("source", keyframeAt == null ? null : timestamp(keyframeAt), Types.TIMESTAMP_WITH_TIMEZONE)
                .param("reason", sanitize(Objects.requireNonNull(reason, "reason")), Types.VARCHAR)
                .update() == 1;
    }

    @Override
    public boolean invalidateTextBeforeWrite(String eventId, long expectedGeneration) {
        return jdbc.sql(INVALIDATE_TEXT).param("eventId", Objects.requireNonNull(eventId, "eventId"))
                .param("generation", expectedGeneration).update() == 1;
    }

    @Override
    public boolean tagEdited(String eventId) {
        return jdbc.sql(TAG_EDITED).param("eventId", Objects.requireNonNull(eventId, "eventId")).update() == 1;
    }

    @Override
    public boolean giveUpText(String eventId, String error, Instant nextAttemptAt, long expectedGeneration) {
        return failureLike(GIVE_UP_TEXT, eventId, error, nextAttemptAt, expectedGeneration);
    }

    @Override
    public boolean postponeText(String eventId, String error, Instant nextAttemptAt, long expectedGeneration) {
        return failureLike(POSTPONE_TEXT, eventId, error, nextAttemptAt, expectedGeneration);
    }

    private boolean failureLike(String sql, String eventId, String error, Instant nextAttemptAt, long generation) {
        return jdbc.sql(sql)
                .param("eventId", Objects.requireNonNull(eventId, "eventId"))
                .param("next", timestamp(Objects.requireNonNull(nextAttemptAt, "nextAttemptAt")),
                        Types.TIMESTAMP_WITH_TIMEZONE)
                .param("error", sanitize(error), Types.VARCHAR)
                .param("generation", generation)
                .update() == 1;
    }

    @Override
    public boolean resetPoint(String eventId) {
        return jdbc.sql(RESET_POINT)
                .param("eventId", Objects.requireNonNull(eventId, "eventId"))
                .update() == 1;
    }

    @Override
    public int resetAll() {
        return jdbc.sql(RESET).update();
    }

    /**
     * 장부에 넣을 오류 요약: 제어 문자(줄바꿈·탭·NUL 등)를 공백으로 — 특히 NUL 은 Postgres text 에 넣을 수 없어 실패 기록
     * 자체가 실패한다. 그다음 {@value #MAX_ERROR_LENGTH}자로 자르되 surrogate pair 를 반으로 가르지 않는다.
     */
    static String sanitize(String error) {
        if (error == null) {
            return null;
        }
        StringBuilder b = new StringBuilder(Math.min(error.length(), MAX_ERROR_LENGTH));
        for (int i = 0; i < error.length() && b.length() < MAX_ERROR_LENGTH; i++) {
            char c = error.charAt(i);
            b.append(Character.isISOControl(c) ? ' ' : c);
        }
        if (b.length() == MAX_ERROR_LENGTH && Character.isHighSurrogate(b.charAt(b.length() - 1))) {
            b.setLength(b.length() - 1);
        }
        return b.toString();
    }

    /** box 네 칸이 모두 있을 때만(구 엣지·관측 단절은 비어 있을 수 있다). */
    private static int[] box(ResultSet rs) throws SQLException {
        int x = rs.getInt("box_x");
        boolean missing = rs.wasNull();
        int y = rs.getInt("box_y");
        missing |= rs.wasNull();
        int w = rs.getInt("box_w");
        missing |= rs.wasNull();
        int h = rs.getInt("box_h");
        missing |= rs.wasNull();
        return missing ? null : new int[] {x, y, w, h};
    }

    private static OffsetDateTime timestamp(Instant t) {
        return OffsetDateTime.ofInstant(t, ZoneOffset.UTC);
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        OffsetDateTime t = rs.getObject(column, OffsetDateTime.class);
        return t == null ? null : t.toInstant();
    }
}
