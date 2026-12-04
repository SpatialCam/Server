package com.spatialcam.server.recording;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;

import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;

import com.spatialcam.server.clip.ClipStored;
import com.spatialcam.server.clip.SegmentStored;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * 체류 전체 영상(연속 녹화 조각)의 재생 정보. 이벤트 → (카메라, episode) → {@link Playback}. 소유 확인은 부르는 쪽(피드는 이미 내
 * 카메라 이벤트만, 재생 목록 API 는 피드와 같은 소유 조회 뒤)이 한다.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class RecordingService {

    private final RecordingStore store;
    private final SegmentProperties props;
    /** 시험이 run 끝 판정 시각을 고정할 수 있게 바꿀 수 있다(빈 Clock 은 없다 — SearchService 와 같은 기본). */
    Clock clock = Clock.systemUTC();
    private final ApplicationEventPublisher events;

    /**
     * 피드 항목의 recording 필드.
     *
     * @param hls     재생 목록 경로(같은 출처, 쿠키 인증)
     * @param live    아직 녹화 중(재생 목록에 ENDLIST 없음)
     * @param inSec   재생 목록 시간축에서 체류 창의 시작(초)
     * @param outSec  창의 끝(초) — live 면 null
     */
    public record Recording(String hls, boolean live, double inSec, Double outSec) {
    }

    /** 이벤트마다(LOITERING 이고 재생할 조각이 있는 것만). 한 페이지를 카메라별 몇 번의 조회로. */
    public Map<String, Recording> forEvents(Collection<String> eventIds) {
        Map<String, Recording> out = new HashMap<>();
        Map<String, RecordingStore.CameraEpisode> episodes = store.episodesOf(eventIds);
        if (episodes.isEmpty()) {
            return out;
        }
        Map<String, List<Map.Entry<String, RecordingStore.CameraEpisode>>> byCamera = episodes.entrySet().stream()
                .collect(Collectors.groupingBy(e -> e.getValue().cameraId()));
        byCamera.forEach((camera, list) -> {
            Map<String, RecordingStore.Raw> raw = store.load(camera,
                    list.stream().map(e -> e.getValue().episodeId()).distinct().toList());
            Map<String, Playback> computed = new HashMap<>();
            raw.forEach((ep, r) -> {
                Playback p = Playback.of(ep, r, props, clock.instant());
                if (p != null) {
                    computed.put(ep, p);
                }
            });
            for (Map.Entry<String, RecordingStore.CameraEpisode> e : list) {
                Playback p = computed.get(e.getValue().episodeId());
                if (p != null) {
                    out.put(e.getKey(), new Recording(hlsPath(e.getKey()), p.live(), p.inSec(), p.outSec()));
                }
            }
        });
        return out;
    }

    /** 이벤트 하나의 재생 목록 재료(소유 확인 뒤에 부를 것). 조각이 없으면 empty. */
    public Optional<Playback> forEvent(String eventId) {
        RecordingStore.CameraEpisode ce = store.episodesOf(List.of(eventId)).get(eventId);
        if (ce == null) {
            return Optional.empty();
        }
        RecordingStore.Raw raw = store.load(ce.cameraId(), List.of(ce.episodeId())).get(ce.episodeId());
        return raw == null ? Optional.empty() : Optional.ofNullable(Playback.of(ce.episodeId(), raw, props, clock.instant()));
    }

    public static String hlsPath(String eventId) {
        return "/api/events/" + URLEncoder.encode(eventId, StandardCharsets.UTF_8).replace("+", "%20") + "/hls/index.m3u8";
    }

    /**
     * 조각 도착 → 그 조각에 적힌 체류의 이벤트마다 event.updated(클립 도착과 같은 신호 — 피드가 recording 을 다시 받는다).
     * 적히지 않은 앞 조각은 그 체류의 STARTED 이전 구간이라 그때 신호할 이벤트가 아직 없다. 부가 기능이라 실패는 로그만.
     */
    @EventListener
    public void on(SegmentStored e) {
        try {
            for (String eventId : store.eventsOf(e.cameraId(), e.episodeIds())) {
                events.publishEvent(new ClipStored(eventId, e.cameraId()));
            }
        } catch (RuntimeException ex) {
            log.warn("segment signal failed (camera={}): {}", e.cameraId(), ex.getClass().getSimpleName());
        }
    }
}
