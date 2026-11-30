package com.spatialcam.server.search;

import java.time.Instant;
import java.util.List;
import java.util.Set;

/**
 * 검색이 Postgres(원본)에서 읽는 것: 소유자의 카메라 목록(격리 필터의 입력), 그리고 필터만 질의(8.4)의 최신순 결과.
 */
public interface SearchStore {

    /** 이 사용자가 소유한 카메라. 매 요청 원본에서 읽는다 — 클라이언트가 보낸 카메라 목록은 받지 않는다(12절). */
    Set<String> ownedCameras(long ownerId);

    /** 접힌 결과 하나: 대표 이벤트(그 episode 의 가장 최근)와 접기 키. */
    record Folded(String eventId, String episodeKey) {
    }

    /**
     * 필터만 질의: 조건에 맞는 인덱싱 대상 이벤트(LOITERING / FALL / TRANSIT)를 episode 로 접어 최신순으로.
     *
     * @param cameraIds 소유 카메라 (비면 안 된다)
     * @param from      발생 시각 하한(포함), 없으면 null
     * @param to        상한(제외), from 과 함께
     * @param hoursKst  KST 시 목록, 없으면 null
     */
    List<Folded> newest(Set<String> cameraIds, Instant from, Instant to, Set<Integer> hoursKst, int limit);
}
