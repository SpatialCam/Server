package com.spatialcam.server.recording;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Map;

/** 체류 재생에 필요한 원재료 읽기(V21 조각 + 체류 이벤트). 계산은 {@link Playback}. */
public interface RecordingStore {

    /** 조각 1개(재생 목록 원소). */
    record Segment(String runId, int index, long startMs, long endMs, int segmentEnd, String contentType, int initSize,
                   long totalBytes, String objectKey, Instant receivedAt) {
    }

    /**
     * 체류 이벤트에서 읽은 시각.
     *
     * @param episodeStartMs STARTED 의 episode_start_wall_ms(없거나 0 이면 null)
     * @param startedMs      STARTED 발생 시각(없으면 null)
     * @param endedMs        ENDED 발생 시각(아직 없으면 null)
     */
    record EpisodeTimes(Long episodeStartMs, Long startedMs, Long endedMs) {
    }

    /**
     * 그 episode 가 적힌 run 하나의 요약 + 창 근처 조각.
     *
     * @param segments       창 시작 뒤 ~ 마지막으로 적힌 조각 끝 앞의 조각(SQL 에서 자른다 — 2 h run 전체를 읽지 않게)
     * @param lastWrittenEnd 그 run 에서 그 episode 가 적힌 마지막 조각의 end
     * @param closed         그 run 에 RUN_END·INTERRUPTED 조각이 있음
     * @param lastReceived   그 run 의 마지막 수신
     * @param maxStart       그 run 의 가장 늦은 조각 start(체류 끝 뒤에 조각이 더 있는지 — 체류가 끝났다는 증거)
     */
    record Run(List<Segment> segments, long lastWrittenEnd, boolean closed, Instant lastReceived, long maxStart) {
    }

    /** 체류 하나의 원재료: 시각 + 그 episode 가 적힌 run 들. */
    record Raw(EpisodeTimes times, Map<String, Run> runs) {
    }

    /**
     * (카메라, episode) 마다. 적힌 조각이 하나도 없는 episode 는 빠진다.
     *
     * @param linkMarginMs 창 시작 = 체류 시작 − linkMarginMs (PRE + 1 s) — 그보다 앞에서 끝나는 조각은 읽지 않는다
     */
    Map<String, Raw> load(String cameraId, Collection<String> episodeIds, long linkMarginMs);

    /** 그 카메라에서 이 episode 들의 체류 시각(이벤트가 하나라도 있는 episode 만 — GC 의 "남아 있음" 판정). */
    Map<String, EpisodeTimes> times(String cameraId, Collection<String> episodeIds);

    /**
     * 재생 목록 API 의 소유 확인 + episode 를 한 번에(검토 S2 — 피드 조회 전체를 돌리지 않는다). 내 카메라의 LOITERING 이벤트이고
     * episode_id 가 있을 때만. (삭제된 사람 제외 규칙은 UNKNOWN_DETECTED 에만 걸리므로 LOITERING 에는 해당 없다.)
     */
    java.util.Optional<CameraEpisode> ownedEpisode(long ownerId, String eventId);

    /** 이벤트 id → (카메라, episode). LOITERING 이고 episode_id 가 있는 것만. */
    Map<String, CameraEpisode> episodesOf(Collection<String> eventIds);

    record CameraEpisode(String cameraId, String episodeId) {
    }

    /**
     * episode → 그 체류 STARTED 이벤트의 자기 클립 대표 프레임 key(체류 영상의 포스터, 12-05 사용자 결정 — "자리 떠남" 카드 썸네일).
     * STARTED 가 여럿이면 가장 이른 것 중 대표 프레임이 있는 것. 클립 행의 카메라 = 이벤트 카메라일 때만({@code ClipLinks} 와 같은
     * 심층 방어). 없는 episode 는 빠진다.
     *
     * <p>한계(12-05 사용자 결정 — 문서화): STARTED 가 병합 클립의 extra 이벤트(clip_event_links)로만 클립을 가지면 포스터는 null 이다
     * (자기 클립 행만 본다). STARTED 클립이 늦게 오면 StayFrameStored 신호로 같은 체류 카드가 다시 받는다.
     */
    Map<String, String> startedKeyframes(String cameraId, Collection<String> episodeIds);

    /** 그 카메라에서 이 episode 들에 속한 이벤트 id(조각 도착 → event.updated 신호 대상). */
    List<String> eventsOf(String cameraId, Collection<String> episodeIds);
}
