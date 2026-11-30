package com.spatialcam.server.search;

import java.time.Instant;
import java.util.List;

/**
 * RAG 인덱싱 장부(V10 {@code event_index}) 포트. 인덱싱 워커만 쓴다 — 수신 경로(이벤트·클립)는 이 장부를 모른다.
 *
 * <p>순서 규칙(rag_design 9.3): 워커는 <b>Qdrant 쓰기가 성공한 뒤에</b> {@link #markTextIndexed} / {@link #markImageIndexed}
 * 를 부른다. 그래서 장부의 "인덱싱됨" 은 항상 Qdrant 에 실제로 있는 것보다 늦거나 같다(앞서지 않는다).
 */
public interface EventIndexStore {

    /**
     * 할 일이 있는 이벤트 하나.
     *
     * @param eventId     이벤트 id
     * @param cameraId    카메라 id (Qdrant payload)
     * @param type        proto EventType 숫자
     * @param wallTime    발생 시각
     * @param needsText   text 벡터를 (다시) 써야 함 — 장부 행이 없거나 text_indexed_at 이 null
     * @param needsImage  대표 프레임이 있는데 이미지 벡터를 아직 안 씀
     * @param pointExists Qdrant 포인트가 이미 있음(최초 upsert 성공 = text_hash 있음) → upsert 대신 update_vectors 로
     *                    써야 다른 벡터가 지워지지 않는다(7절)
     * @param textHash    마지막으로 쓴 문장의 hash (없으면 null) — 다시 렌더링한 결과와 같으면 재임베딩 생략
     * @param keyframeKey 대표 프레임 오브젝트 키 (없으면 null)
     * @param attempts    지금까지 연속 실패 횟수 — 다음 backoff 계산용
     */
    record Task(String eventId, String cameraId, int type, Instant wallTime,
                boolean needsText, boolean needsImage, boolean pointExists,
                String textHash, String keyframeKey, int attempts) {
    }

    /**
     * 지금 처리할 이벤트들. 인덱싱 대상 type(LOITERING / FALL / TRANSIT, rag_design 4절)만, backoff 가 끝난 것만,
     * 최근 발생 순(실시간 이벤트가 밀린 재구축 작업 뒤에서 기다리지 않게). 장부 행이 없는 이벤트도 포함한다(backfill 없음).
     *
     * @param now   backoff 기준 시각
     * @param limit 한 번에 가져올 최대 개수(배치)
     */
    List<Task> due(Instant now, int limit);

    /**
     * text 벡터를 Qdrant 에 쓴 뒤 호출. 장부 행이 없으면 만든다. 성공이므로 실패 상태(attempts 등)를 지운다.
     * 이벤트가 그 사이 지워졌으면 아무것도 하지 않는다.
     *
     * @param profileVersion 렌더링 당시 그 카메라의 camera_profile_versions.version (없으면 0)
     * @return 기록했으면 true, 이벤트가 없어 건너뛰었으면 false
     */
    boolean markTextIndexed(String eventId, String textHash, long profileVersion, String textModel, Instant at);

    /** 이미지 벡터를 Qdrant 에 쓴 뒤 호출. 나머지는 {@link #markTextIndexed} 와 같다. */
    boolean markImageIndexed(String eventId, String imageModel, Instant at);

    /**
     * 실패 기록: attempts 1 증가, 다음 시도 시각, 오류 요약(길이 제한). 성공한 상태(hash·indexed_at)는 건드리지 않는다.
     *
     * @param error         진단용 요약 — 검색어·문장 원문을 넣지 말 것(rag_design 12절)
     * @param nextAttemptAt 이 시각 전에는 {@link #due} 에 나오지 않는다
     * @return 기록했으면 true, 이벤트가 없어 건너뛰었으면 false
     */
    boolean recordFailure(String eventId, String error, Instant nextAttemptAt);
}
