package com.spatialcam.server.search;

import java.time.Instant;
import java.util.List;

/**
 * RAG 인덱싱 장부(V10 {@code event_index}) 포트. 인덱싱 워커만 쓴다 — 수신 경로(이벤트·클립)는 이 장부를 모른다.
 *
 * <h2>호출 계약 (워커, rag_design 9.3)</h2>
 * <ul>
 *   <li><b>단일 스레드</b>: 이 장부의 쓰기는 인덱싱 워커 스레드 하나만 부른다. AFTER_COMMIT 알림(EventRecorded·ClipStored)은
 *       워커를 깨우기만 하고 직접 쓰지 않는다. 같은 이벤트를 두 스레드가 동시에 처리하는 경우를 막는 장치는 여기에 없다
 *       (6-3 의 태그 수정만 예외 — 세대 번호로 보호, 아래).</li>
 *   <li><b>순서</b>: Qdrant 쓰기가 성공한 뒤에 {@link #markTextIndexed} / {@link #markImageIndexed}. 그래서 장부의 "인덱싱됨" 은
 *       Qdrant 에 실제로 있는 것보다 앞서지 않는다.</li>
 *   <li><b>text 와 image 의 실패 상태는 따로다</b>(V13): text = {@link #recordFailure}(attempts·next_attempt_at),
 *       image = {@link #recordImageFailure}(image_attempts·image_next_attempt_at)·{@link #markImageSkipped}. 각 성공 기록은
 *       자기 쪽 상태만 지운다 — 깨진 대표 프레임의 반복 실패·포기가 텍스트 재렌더링(이름 변경·태그 수정)을 막지 않게.</li>
 *   <li><b>프로필 version 은 렌더링 전에</b> 읽는다(camera_profile_versions). 렌더링 중 이름이 바뀌면 옛 version 이 기록돼 다음
 *       sweep(6-3, version 비교)이 다시 렌더링한다 — 렌더링 후에 읽으면 새 version 으로 옛 문장이 기록돼 영영 안 고쳐진다.</li>
 *   <li><b>포인트가 Qdrant 에 없다는 응답</b>(update_vectors 404 등 — Qdrant 볼륨 유실, 재구축, 6-3 숨김 해제)이면
 *       {@link #resetPoint} 후 다음 sweep 에서 upsert 로 다시 만든다. 그냥 실패로 두면 무한 backoff 가 된다.</li>
 *   <li><b>오류 기록</b>에는 상태 코드와 예외 클래스명만 넣는다. 응답 본문을 넣지 않는다 — 임베딩 서비스의 검증 오류(422)는
 *       입력 문장을 그대로 되돌려 주므로 이벤트 문장(이름 포함)이 장부에 남는다(rag_design 12절).</li>
 *   <li><b>무엇을 실패로 세는가</b>: {@link #recordFailure} 는 <b>그 이벤트 고유의 실패</b>(422 등 입력 거부, 렌더링 불가, 해석
 *       불가 응답)에만 쓴다. 의존 서비스 장애(연결 실패·timeout·503 등)는 워커 전체가 쉬고 이벤트별 attempts 를 올리지
 *       않는다 — 그렇지 않으면 장애 한 번에 대기 중인 이벤트가 전부 포기된다({@link IndexingFailures}).</li>
 *   <li><b>포기</b>: attempts 가 상한(spatialcam.rag.max-attempts, 기본 5)에 닿으면 {@link #due} 에 더는 나오지 않는다.
 *       attempts 를 0 으로 되돌리는 쓰기만 다시 살린다: {@link #resetPoint}, 그리고 6-3 태그 수정(아래).</li>
 * </ul>
 *
 * <h2>태그 수정과의 경합 (세대 번호)</h2>
 * 워커가 옛 태그로 렌더링하는 사이 6-3 태그 수정이 {@code text_indexed_at = null} 로 만들면, 워커의 성공 기록이 그것을 다시
 * "인덱싱됨" 으로 덮어 새 태그가 영영 임베딩되지 않는다(lost update). 그래서 태그 수정은 {@code text_generation} 을 +1 하고
 * (행이 없으면 세대 1 로 만든다), 워커는 {@link #due} 의 {@link Task#textGeneration()} 을 {@link #markTextIndexed} 에 그대로
 * 돌려준다. 세대가 다르면 기록하지 않고 false — 다음 sweep 이 새 태그로 다시 한다(Qdrant 쓰기는 멱등).
 *
 * <p><b>6-3 태그 수정이 할 일 (계약)</b>: 한 문장으로 {@code text_indexed_at = null, text_hash = null, text_generation =
 * text_generation + 1, attempts = 0, next_attempt_at = null}(행이 없으면 세대 1 로 insert). attempts 를 되돌리는 이유: 입력이
 * 바뀌었으니 예전 실패(포기 포함)는 더 이상 근거가 아니다 — 사용자가 태그를 고치는 것이 포기된 이벤트의 복구 경로가 된다.
 * text_hash 를 비우는 이유(6-3 D 검토 M-1, ABA): 남기면 "B 를 Qdrant 에 쓴 뒤 장부 기록 전에 A 로 되돌림" 에서 다음 사이클이
 * hash == H(A) 로 재임베딩을 건너뛰어 description A · 벡터 B 로 굳는다. 그래서 태그 수정 뒤에는 항상 다시 임베딩한다.
 * (V10 SQL 주석의 "text_hash = 마지막으로 Qdrant 에 쓴 문장" 은 이제 "마지막으로 쓴 것으로 <b>확인된</b> 문장, 태그 수정 뒤엔 없음" 이다 —
 * 마이그레이션 체크섬 때문에 SQL 주석은 고치지 않는다.)
 *
 * <p><b>실패 기록도 세대를 본다</b>(검토 S-2): {@link #recordFailure}·{@link #giveUpText}·{@link #postponeText} 는 그 실패를 낸
 * 문장의 세대({@link Task#textGeneration()})일 때만 기록한다 — 옛 문장의 실패가 새 문장의 attempts·backoff 를 덮지 않게.
 */
public interface EventIndexStore {

    /**
     * 할 일이 있는 이벤트 하나.
     *
     * @param eventId        이벤트 id
     * @param cameraId       카메라 id (Qdrant payload)
     * @param type           proto EventType 숫자
     * @param classId        주체 클래스 (Qdrant payload)
     * @param episodeKey     접기 키 — Loitering 이면 payload 의 episode_id, 아니면(또는 비었으면) event_id (rag_design 4절)
     * @param wallTime       발생 시각
     * @param needsText      text 벡터를 (다시) 써야 함 — 장부 행이 없거나 text_indexed_at 이 null, 또는 그 카메라의 프로필
     *                       version 이 기록된 text_profile_version 보다 새로움(이름 변경 재렌더링, 6-3 C — 다시 렌더링해 문장이
     *                       같으면 version 만 기록)
     * @param needsImage     대표 프레임이 있는데 이미지 벡터를 아직 안 씀 — 또는 클립에 대표 프레임이 없고 그 판을 아직 skip 으로
     *                       기록하지 않음(keyframeKey null → 워커가 "keyframe-absent" 로 확정)
     * @param pointExists    Qdrant 포인트가 이미 있음(text 나 image 중 하나라도 쓴 적 있음) → upsert 대신 update_vectors 로
     *                       써야 다른 벡터가 지워지지 않는다(7절). false 면 upsert 로 포인트를 만든다
     * @param textHash       마지막으로 쓴 문장의 hash (없으면 null) — 다시 렌더링한 결과와 같고 모델도 같으면 재임베딩 생략
     * @param textModel      그 문장을 임베딩한 모델 (없으면 null) — 같은 차원의 다른 모델로 바꾼 뒤 옛 벡터를 그대로 두지 않게
     * @param textGeneration 지금 문장 입력의 세대 — {@link #markTextIndexed} 에 그대로 돌려줄 값 (행이 없으면 0)
     * @param keyframeKey    대표 프레임 오브젝트 키 (없으면 null)
     * @param attempts       text 작업의 연속 실패 횟수 — 다음 backoff 계산용
     * @param imageAttempts  image 작업의 연속 실패 횟수 — 다음 backoff 계산용
     * @param box            주체 box {x, y, w, h}(원본 프레임 px) — person crop 용, 없으면 null
     * @param frameWidth     원본 프레임 너비(V8, 0 = 모름 — 구 엣지·관측 단절)
     * @param frameHeight    원본 프레임 높이(0 = 모름)
     * @param phase          Loitering phase(payload, proto enum 이름 또는 숫자) — crop 대상 판정, 아니면 null
     * @param transitEnd     Transit end(payload) — crop 대상 판정, 아니면 null
     * @param keyframeAt     대표 프레임의 판(clips.updated_at, 없으면 null) — 이미지 기록에 그대로 돌려준다. 그 사이 클립이 다시
     *                       오면 기록된 판이 달라 다음 due 가 새 프레임으로 다시 한다
     * @param imageIndexed   이미지 벡터가 기록돼 있다(옛 대표 프레임의 것일 수 있다) — 새 프레임이 skip·실패·crop 없음이면 워커가
     *                       Qdrant 의 옛 frame·person 벡터를 지운다
     */
    record Task(String eventId, String cameraId, int type, int classId, String episodeKey, Instant wallTime,
                boolean needsText, boolean needsImage, boolean pointExists,
                String textHash, String textModel, long textGeneration, String keyframeKey, int attempts,
                int imageAttempts, int[] box, int frameWidth, int frameHeight, String phase, String transitEnd,
                Instant keyframeAt, boolean imageIndexed) {
    }

    /**
     * 지금 처리할 이벤트들. 인덱싱 대상 type(LOITERING / FALL / TRANSIT, rag_design 4절)만, 최근 발생 순(실시간 이벤트가 밀린
     * 재구축 작업 뒤에서 기다리지 않게). 장부 행이 없는 이벤트도 포함한다(backfill 없음). text·image 할 일을 각자 판정한다:
     * 그쪽 backoff 가 끝났고 포기하지 않았을 때만(attempts / image_attempts &lt; maxAttempts, image 는 skip 아님) needs 가 true —
     * 둘 중 하나라도 true 인 이벤트만 나온다. 대표 프레임이 바뀐 이벤트(클립 재전송 — {@link Task#keyframeAt()} 가 기록과 다름)는
     * 이미지 상태(인덱싱됨·skip·포기)와 무관하게 다시 image 할 일이 된다.
     * <p>text 할 일과 image 할 일을 <b>각자의 limit</b> 으로 가져와 합친다(같은 이벤트는 한 번) — 재구축 때 텍스트 처리량이 이미지
     * 상한에 묶이지 않게. 그래서 결과에는 needsText 가 textLimit 보다, needsImage 가 imageLimit 보다 많을 수 있다(다른 쪽
     * limit 으로 들어온 이벤트가 이쪽 할 일도 가진 경우) — 워커가 각자 상한만큼만 처리한다.
     *
     * @param now         backoff 기준 시각
     * @param textLimit   text 할 일로 가져올 최대 개수(텍스트 배치)
     * @param imageLimit  image 할 일로 가져올 최대 개수(0 이면 image 할 일로는 가져오지 않음 — 이미지 쪽만 쉬는 중)
     * @param maxAttempts 이만큼 실패한 이벤트는 제외 (포기)
     * @param withImage   false 면 image 할 일을 판정하지 않는다(needsImage 항상 false, imageLimit 무시) — 이미지 벡터를 끈 설정
     */
    List<Task> due(Instant now, int textLimit, int imageLimit, int maxAttempts, boolean withImage);

    /** text 만 limit 개, image 도 limit 개 — 테스트·호환용. */
    default List<Task> due(Instant now, int limit, int maxAttempts, boolean withImage) {
        return due(now, limit, limit, maxAttempts, withImage);
    }

    /**
     * text 벡터를 Qdrant 에 쓴 뒤 호출. 장부 행이 없으면 만든다. 성공이므로 실패 상태(attempts 등)를 지운다.
     *
     * @param profileVersion     렌더링 <b>전에</b> 읽은 그 카메라의 camera_profile_versions.version (없으면 0)
     * @param expectedGeneration 이 렌더링의 입력이 된 {@link Task#textGeneration()}
     * @return 기록했으면 true. false = 그 사이 태그가 바뀌었거나(세대 불일치) 이벤트가 사라짐 — 어느 쪽이든 "인덱싱됨" 이 아니고
     *         워커는 다음 sweep 에 맡긴다
     */
    boolean markTextIndexed(String eventId, String textHash, long profileVersion, String textModel,
                            long expectedGeneration, Instant at);

    /**
     * 텍스트를 다시 임베딩해 Qdrant 에 쓰기 <b>직전</b>에 부른다(write-ahead invalidation, 6-3 D 재검토 SF-1): text_indexed_at 과
     * text_hash 를 비운다(CHECK 를 지키도록 함께). 쓰기 결과가 불확실하면(응답 유실 timeout → 워커 쉼, markTextIndexed 의 DB 실패,
     * 크래시) 장부에 옛 hash 가 남아 있으면 안 된다 — 프로필 이름을 되돌리거나 지운 뒤 다시 렌더링한 문장이 옛 hash 와 같으면 다음
     * 사이클이 재임베딩을 건너뛰어, 피드는 옛 문장인데 Qdrant 에는 실제로 써진 새 문장(지운 이름 포함)이 굳는다. 비워 두면 다음
     * 사이클은 반드시 다시 쓴다(upsert·update_vectors 는 멱등). 쓰기가 성공하면 {@link #markTextIndexed} 가 다시 채운다.
     * <p>포인트 존재 판단(text_hash ∨ image_indexed_at)에서 text 쪽이 빠지지만 이미지 벡터가 있으면 여전히 "있음" 이라
     * update_vectors 로 간다(이미지 벡터 보존). 이미지가 없으면 upsert — 그 포인트에는 text 벡터뿐이다. profile version·model 은 그대로.
     * <p>포기할 때 옛 text 벡터를 <b>지우기 전에도</b> 부른다(재검토 S-1) — 삭제 결과가 불확실하거나 {@link #giveUpText} 가 실패해도
     * 옛 hash 가 "인덱싱됨" 으로 남지 않게.
     *
     * @param expectedGeneration 쓰려는 문장 입력의 세대 — 그 사이 태그가 바뀌었으면(이미 비워져 있다) 건드리지 않는다
     * @return 비웠으면 true, hash 가 이미 없거나·세대가 다르거나·행이 없으면 false
     */
    boolean invalidateTextBeforeWrite(String eventId, long expectedGeneration);

    /**
     * 이미지 벡터를 Qdrant 에 쓴 뒤 호출. 실패 상태를 지운다. 이벤트가 사라졌으면 false.
     *
     * @param keyframeAt 이 벡터를 만든 대표 프레임의 판({@link Task#keyframeAt()}). null 이면 지금 clips 의 값
     */
    boolean markImageIndexed(String eventId, String imageModel, Instant keyframeAt, Instant at);

    /** 지금 clips 의 판으로 기록 — 테스트용. */
    default boolean markImageIndexed(String eventId, String imageModel, Instant at) {
        return markImageIndexed(eventId, imageModel, null, at);
    }

    /**
     * <b>text 작업</b>의 실패 기록: attempts 1 증가, 다음 시도 시각, 오류 요약. 성공한 상태(hash·indexed_at)와 image 상태는 건드리지 않는다.
     *
     * @param error         상태 코드·예외 클래스명만 (응답 본문 금지 — 위 계약). 제어 문자는 지우고 길이는 자른다
     * @param nextAttemptAt      이 시각 전에는 {@link #due} 에 나오지 않는다 (null 불가)
     * @param expectedGeneration 실패한 문장 입력의 {@link Task#textGeneration()} — 그 사이 태그가 바뀌었으면 기록하지 않는다
     * @return 기록했으면 true, 이벤트가 없거나 세대가 달라 건너뛰었으면 false
     */
    boolean recordFailure(String eventId, String error, Instant nextAttemptAt, long expectedGeneration);

    /**
     * <b>image 작업</b>의 실패 기록: image_attempts 1 증가, 다음 시도 시각, 오류 요약. text 상태는 건드리지 않는다.
     * 같은 규칙: 이벤트 고유 실패(디코딩 불가·입력 거부)에만, 오류에는 상태 코드·예외 클래스명만. 대표 프레임이 바뀐 뒤의 첫
     * 실패면 1 부터 다시 센다. 옛 프레임의 인덱싱 기록은 지운다.
     *
     * @param keyframeAt 시도한 대표 프레임의 판(null 이면 지금 clips 의 값)
     * @return 기록했으면 true, 이벤트가 없어 건너뛰었으면 false
     */
    boolean recordImageFailure(String eventId, String error, Instant keyframeAt, Instant nextAttemptAt);

    /** 지금 clips 의 판으로 기록 — 테스트용. */
    default boolean recordImageFailure(String eventId, String error, Instant nextAttemptAt) {
        return recordImageFailure(eventId, error, null, nextAttemptAt);
    }

    /**
     * 이미지 벡터를 만들지 않기로 확정(사유: 대표 프레임 오브젝트 없음, 디코딩 불가 등 — 다시 해도 같은 결과). 이후 due 의 image 할
     * 일에서 빠진다 — 대표 프레임이 바뀌면(클립 재전송) 다시 할 일이 되고, {@link #resetPoint}·{@link #resetAll} 도 되돌린다.
     * 포인트 존재 판단에는 쓰지 않는다(벡터를 쓴 것이 아님). 이미지 실패 상태를 지운다.
     *
     * @param reason     짧은 사유(로그·장부용, 사용자 데이터 없음)
     * @param keyframeAt skip 을 판정한 대표 프레임의 판(null 이면 지금 clips 의 값)
     * @return 기록했으면 true, 이벤트가 없어 건너뛰었으면 false
     */
    boolean markImageSkipped(String eventId, String reason, Instant keyframeAt);

    /** 지금 clips 의 판으로 기록 — 테스트용. */
    default boolean markImageSkipped(String eventId, String reason) {
        return markImageSkipped(eventId, reason, null);
    }

    /**
     * 6-3 태그 수정(위 계약): 한 문장으로 text_indexed_at = null, text_hash = null, text_generation + 1, attempts = 0,
     * next_attempt_at = null(행이 없으면 세대 1 로 만든다). <b>워커 스레드가 아니라 요청 트랜잭션에서</b> 부르는 유일한 쓰기 — 렌더링 중이던 워커의 기록은 세대가 달라
     * 거부된다({@link #markTextIndexed}). 포기한 이벤트도 attempts 가 0 이 되어 다시 인덱싱된다(입력이 바뀌었으니 예전 실패는 근거가
     * 아니다).
     *
     * @return 기록했으면 true, 이벤트가 없어 건너뛰었으면 false
     */
    boolean tagEdited(String eventId);

    /**
     * <b>text 작업을 포기</b>하는 마지막 실패를 한 문장으로 기록: {@link #recordFailure} 와 같이 attempts + 1·다음 시도·오류를 적고,
     * 같은 문장에서 text 기록(hash·profile version·model·indexed_at·render version)을 비운다 — 둘 사이에 죽어도 장부가 "인덱싱됨"
     * 으로 남지 않는다. 워커가 Qdrant 의 옛 text 벡터를 지운 뒤 부른다(옛 이름으로 만든 벡터가 남지 않게 — 6-3 C 검토 S-2).
     * image 상태는 그대로.
     * <p>포기 행은 attempts 가 상한이라 due 에 나오지 않는다 — 프로필 version·템플릿 버전(ko-3 등)이 바뀌어도 되살아나지 않고,
     * {@link #resetPoint}·{@link #resetAll}·태그 수정(attempts 를 0 으로)만 되살린다.
     *
     * @param expectedGeneration 포기한 문장 입력의 세대 — 그 사이 태그가 바뀌었으면 기록하지 않는다(새 문장은 새로 시작)
     * @return 기록했으면 true, 이벤트가 없거나 세대가 달라 건너뛰었으면 false
     */
    boolean giveUpText(String eventId, String error, Instant nextAttemptAt, long expectedGeneration);

    /**
     * text 작업을 attempts 를 올리지 않고 미룬다(다음 시도 시각·오류만) — 포기하면서 옛 벡터를 지우려다 Qdrant 가 요청을 거부했을 때:
     * 포기를 기록하면 옛 벡터가 영영 남으므로 backoff 뒤 다시 지운다.
     *
     * @param expectedGeneration 미룰 문장 입력의 세대 — 그 사이 태그가 바뀌었으면 기록하지 않는다(새 문장의 backoff 를 덮지 않게)
     * @return 기록했으면 true, 이벤트가 없거나 세대가 달라 건너뛰었으면 false
     */
    boolean postponeText(String eventId, String error, Instant nextAttemptAt, long expectedGeneration);

    /**
     * Qdrant 에 포인트가 없다고 확인됐을 때: text·image 의 인덱싱 기록과 실패 상태(image skip 포함)를 함께 비운다 → 다음 {@link #due} 에서
     * needsText·needsImage 가 다시 나오고 pointExists = false(upsert 로 다시 만든다). 세대 번호는 유지한다.
     *
     * @return 장부 행이 있었으면 true
     */
    boolean resetPoint(String eventId);

    /**
     * 모든 이벤트에 {@link #resetPoint} — Qdrant 컬렉션을 새로 만들어야 했을 때(볼륨 유실, 컬렉션 삭제). 그대로 두면 장부는
     * "인덱싱됨" 인데 컬렉션은 비어 있어 검색이 조용히 빈 결과를 낸다. 세대 번호는 유지한다. 포기한 이벤트도 다시 대상이 된다.
     * 워커는 컬렉션을 만들기 <b>전에</b> 부른다 — 생성 후 리셋이 실패하면 다음 초기화는 컬렉션이 있어 리셋을 건너뛰기 때문.
     *
     * @return 리셋한 행 수
     */
    int resetAll();
}
