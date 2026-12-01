package com.spatialcam.server.search;

import java.util.Optional;

/**
 * 렌더링 입력을 Postgres 원본에서 읽는 포트(인덱싱 워커 전용). 사람 이름은 피드·후보와 같은 규칙
 * ({@link com.spatialcam.server.profile.LocalIdResolution})으로 푼다 — 검색 문장과 피드 표시가 같은 사람을 가리키게.
 *
 * <p>소유자 범위를 걸지 않는다: 인덱싱은 사용자 요청이 아니라 시스템 작업이다. 격리는 검색 시점에 Qdrant 의
 * camera_id 필터(내 카메라 목록)가 담당한다(rag_design 12절).
 */
public interface RenderInputStore {

    /**
     * @return 이벤트가 없으면 empty. {@link RenderInput#profileVersion()} 은 이름보다 먼저(주체 이름과 같은 문장에서) 읽는다
     */
    Optional<RenderInput> load(String eventId);

    /** 여러 이벤트를 한 번에(피드 description — 페이지마다). 없는 id 는 빠진다. 기본 구현은 한 건씩. */
    default java.util.Map<String, RenderInput> loadAll(java.util.Collection<String> eventIds) {
        java.util.Map<String, RenderInput> out = new java.util.LinkedHashMap<>();
        for (String id : eventIds) {
            load(id).ifPresent(in -> out.put(id, in));
        }
        return out;
    }
}
