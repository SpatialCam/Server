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

    /** episode(체류) 의 가장 최근 이벤트의 payload phase·dwell_sec 원문(검토 S-6). */
    record EpisodeState(String phase, String dwellSec) {
    }

    /**
     * 체류 episode 마다 가장 최근 LOITERING 이벤트의 상태 — 의미 질의는 순위가 가장 높은 이벤트(STARTED 일 수 있다)를 대표로 보이므로
     * 카드의 단계·머문 시간은 필터 질의(최신 대표)와 같게 이것으로 맞춘다. 없는 키는 빠진다.
     */
    default java.util.Map<String, EpisodeState> episodeLatest(Set<String> cameraIds, Set<String> episodeIds) {
        return java.util.Map.of();
    }

    /**
     * 주어진 이벤트 중 접힌 이동 멈춤(Transit SETTLED, {@link com.spatialcam.server.event.EventFolds})마다 그것을 접은 체류 시작의
     * episode 키(검색 접기 키). 접히지 않은 id 는 빠진다.
     */
    default java.util.Map<String, String> arrivalEpisodes(Set<String> cameraIds, java.util.Collection<String> eventIds) {
        return java.util.Map.of();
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

    /**
     * 필터만 질의 + 사람 조건: 그 사람(들) 중 누구라도 주체·동반으로 나온 이벤트만(OR). profileIds 가 null 이면 사람 조건 없음.
     */
    List<Folded> newest(Set<String> cameraIds, Instant from, Instant to, Set<Integer> hoursKst, Set<String> profileIds,
                        int limit);

    /**
     * 사용자의 카메라에 등록된 이름 → 그 이름의 프로필 id 들(같은 이름이 여러 카메라에 있으면 전부). 삭제된 프로필·이름 없는
     * 프로필은 빠진다. 검색어의 이름 찾기 입력(6-3 A).
     */
    java.util.Map<String, Set<String>> profileNames(long ownerId);

    /**
     * 사람 조건 → 이벤트 id(인덱싱 대상 type 만, 최신 순, 최대 limit). 원본(Postgres)에서 푼다 — 엣지가 보낸 id 를 as-of 규칙
     * ({@link com.spatialcam.server.profile.LocalIdResolution})으로 풀어 그 프로필인 참여 행(주체·동반 모두)이 있는 이벤트.
     * 소유 범위는 cameraIds 로 건다.
     *
     * @param from 날짜 조건 하한(포함, null 이면 없음) — 상한을 줄이기 위해 같이 건다
     * @param to   상한(제외)
     */
    List<String> eventsWithPeople(Set<String> cameraIds, Set<String> profileIds, Instant from, Instant to, int limit);

    /**
     * "함께"(ALL): 사람마다 그 사람의 프로필 id 묶음(같은 이름이 여러 카메라에 있으면 여럿 — 묶음 안은 누구라도)을 받아, 한 이벤트의
     * 참여 행(주체·동반)에 <b>모든 묶음</b>이 나오는 이벤트 id. 그 밖은 {@link #eventsWithPeople} 와 같다(대상 type·as-of·최신 순·소유 범위).
     */
    List<String> eventsWithEveryone(Set<String> cameraIds, List<Set<String>> people, Instant from, Instant to, int limit);

    /** 필터만 질의 + "함께"(ALL) — {@link #eventsWithEveryone} 의 조건을 {@link #newest} 에 건 것. */
    List<Folded> newestWithEveryone(Set<String> cameraIds, Instant from, Instant to, Set<Integer> hoursKst,
                                    List<Set<String>> people, int limit);
}
