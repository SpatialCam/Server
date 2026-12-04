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

    /** 체류 하나의 원재료: 시각 + 그 episode 가 적힌 run 들의 조각 전부(적히지 않은 조각 포함 — 창으로 고른다). */
    record Raw(EpisodeTimes times, Map<String, List<Segment>> runs, Map<String, Long> lastWrittenEndByRun) {
    }

    /** (카메라, episode) 마다. 적힌 조각이 하나도 없는 episode 는 빠진다. */
    Map<String, Raw> load(String cameraId, Collection<String> episodeIds);

    /** 이벤트 id → (카메라, episode). LOITERING 이고 episode_id 가 있는 것만. */
    Map<String, CameraEpisode> episodesOf(Collection<String> eventIds);

    record CameraEpisode(String cameraId, String episodeId) {
    }

    /** 그 카메라에서 이 episode 들에 속한 이벤트 id(조각 도착 → event.updated 신호 대상). */
    List<String> eventsOf(String cameraId, Collection<String> episodeIds);
}
