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

import org.springframework.stereotype.Service;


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

    /**
     * 피드 항목의 recording 필드.
     *
     * @param hls     재생 목록 경로(같은 출처, 쿠키 인증)
     * @param live    아직 녹화 중(재생 목록에 ENDLIST 없음)
     * @param inSec   재생 목록 시간축에서 체류 창의 시작(초)
     * @param outSec  창의 끝(초) — live 면 null
     * @param posterKey 같은 체류 STARTED 의 클립 대표 프레임 key(링크는 피드가 만든다), 없으면 null
     */
    public record Recording(String hls, boolean live, double inSec, Double outSec, String posterKey) {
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
                    list.stream().map(e -> e.getValue().episodeId()).distinct().toList(), Playback.linkMarginMs(props));
            Map<String, Playback> computed = new HashMap<>();
            raw.forEach((ep, r) -> {
                Playback p = Playback.of(ep, r, props, clock.instant());
                if (p != null) {
                    computed.put(ep, p);
                }
            });
            // 재생할 것이 있는 체류만 포스터를 찾는다 — 카메라당 한 번(피드 50건에 N+1 없음)
            Map<String, String> posters = computed.isEmpty() ? Map.of() : store.startedKeyframes(camera, computed.keySet());
            for (Map.Entry<String, RecordingStore.CameraEpisode> e : list) {
                Playback p = computed.get(e.getValue().episodeId());
                if (p != null) {
                    out.put(e.getKey(), new Recording(hlsPath(e.getKey()), p.live(), p.inSec(), p.outSec(),
                            posters.get(e.getValue().episodeId())));
                }
            }
        });
        return out;
    }

    /** 내 이벤트 하나의 재생 목록 재료(소유 확인 포함 — 조회 3번). 남의 것·조각 없음은 empty. */
    public Optional<Playback> forOwnedEvent(long ownerId, String eventId) {
        RecordingStore.CameraEpisode ce = store.ownedEpisode(ownerId, eventId).orElse(null);
        if (ce == null) {
            return Optional.empty();
        }
        RecordingStore.Raw raw = store.load(ce.cameraId(), List.of(ce.episodeId()), Playback.linkMarginMs(props))
                .get(ce.episodeId());
        return raw == null ? Optional.empty() : Optional.ofNullable(Playback.of(ce.episodeId(), raw, props, clock.instant()));
    }

    public static String hlsPath(String eventId) {
        return "/api/events/" + URLEncoder.encode(eventId, StandardCharsets.UTF_8).replace("+", "%20") + "/hls/index.m3u8";
    }

}
