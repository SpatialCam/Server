package com.spatialcam.server.clip;

import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import org.springframework.stereotype.Service;

import com.spatialcam.edge.event.v1.ClipHeader;
import com.spatialcam.server.storage.ObjectStorage;

import lombok.RequiredArgsConstructor;

/**
 * 연속 녹화 조각 저장(ClipHeader.recording_run_id 가 있는 클립, Proto 85ac1eb): 오브젝트 → 행 순서(이벤트 클립과 같은 불변식 —
 * 행이 있으면 오브젝트도 있다). 키 segments/&lt;camera_id&gt;/&lt;run_id&gt;/&lt;segment_index&gt;.&lt;ext&gt;, 같은 키 재전송은 덮어쓴다.
 *
 * <p>검증(proto 주석 그대로): 접두어 위반은 수신기가 PERMISSION_DENIED 로 먼저 끊는다. {@link #invalid} 는 INVALID_ARGUMENT(엣지
 * dead-letter) 목록, {@link #episodeIds}·{@link #segmentEnd} 는 "버리고 수용" 목록이다.
 */
@Service
@RequiredArgsConstructor
public class SegmentIngest {

    /** 조각에 적힌 체류 수 상한(엣지도 16) — 넘는 것은 버리고 수용한다(proto 계약). */
    static final int MAX_EPISODE_IDS = 16;
    static final String TS = "video/mp2t";
    static final String FMP4 = "video/mp4";

    private final ObjectStorage storage;
    private final SegmentStore segments;
    private final org.springframework.context.ApplicationEventPublisher events;

    static boolean isSegment(ClipHeader h) {
        return !h.getRecordingRunId().isEmpty();
    }

    /** INVALID_ARGUMENT 사유, 없으면 empty. */
    static Optional<String> invalid(ClipHeader h) {
        if (h.getSegmentIndex() < 0) {
            return Optional.of("segment_index must be >= 0, got " + h.getSegmentIndex());
        }
        if (!h.getEventId().equals(h.getRecordingRunId() + "-s" + h.getSegmentIndex())) {
            return Optional.of("segment event_id must be <recording_run_id>-s<segment_index>");
        }
        if (h.getEndWallMs() <= h.getStartWallMs()) {
            return Optional.of("segment end_wall_ms must be after start_wall_ms");
        }
        if (h.getSegmentInitSize() >= h.getTotalBytes()) {
            return Optional.of("segment_init_size must be smaller than total_bytes");
        }
        if (TS.equals(h.getContentType()) && h.getSegmentInitSize() != 0) {
            return Optional.of("video/mp2t segment must have segment_init_size 0");
        }
        if (FMP4.equals(h.getContentType()) && h.getSegmentInitSize() == 0) {
            return Optional.of("video/mp4 segment needs segment_init_size");
        }
        return Optional.empty();
    }

    /** 공백·중복을 빼고 헤더 순서대로 최대 {@value #MAX_EPISODE_IDS}개(넘는 것은 버린다). */
    static List<String> episodeIds(ClipHeader h) {
        Set<String> ids = new LinkedHashSet<>();
        for (String id : h.getEpisodeIdsList()) {
            if (!id.isBlank() && ids.size() < MAX_EPISODE_IDS) {
                ids.add(id);
            }
        }
        return List.copyOf(ids);
    }

    /** UNSPECIFIED·모르는 값은 CONTINUES(proto 계약). */
    static int segmentEnd(ClipHeader h) {
        return switch (h.getSegmentEnd()) {
            case SEGMENT_END_RUN_END -> SegmentRecord.RUN_END;
            case SEGMENT_END_INTERRUPTED -> SegmentRecord.INTERRUPTED;
            default -> SegmentRecord.CONTINUES;
        };
    }

    /** 오브젝트 확장자 = 재생 경로의 확장자(.ts / .m4s). 모르는 형식은 저장만 한다(.bin, 재생 목록에서 뺀다). */
    static String extensionOf(String contentType) {
        return switch (contentType) {
            case TS -> ".ts";
            case FMP4 -> ".m4s";
            default -> ".bin";
        };
    }

    /**
     * @param header 검증을 통과한 조각 헤더(total_bytes = 파일 크기 확인됨)
     * @return true = 최초 수신, false = 재전송
     */
    public boolean commit(ClipHeader header, Path staged) {
        String contentType = header.getContentType().isBlank() ? "application/octet-stream" : header.getContentType();
        String objectKey = "segments/" + header.getCameraId().replace('/', '_') + "/" + header.getRecordingRunId() + "/"
                + header.getSegmentIndex() + extensionOf(contentType);
        storage.put(objectKey, staged, contentType);
        List<String> episodes = episodeIds(header);
        boolean first = segments.upsert(new SegmentRecord(header.getCameraId(), header.getRecordingRunId(),
                header.getSegmentIndex(), header.getStartWallMs(), header.getEndWallMs(), segmentEnd(header), contentType,
                header.getSegmentInitSize(), header.getTotalBytes(), header.getTruncated(), objectKey, episodes));
        // 피드의 recording(재생 정보)이 바뀌었다 — 부가 기능이라 실패해도 ack 를 막지 않는다
        if (!episodes.isEmpty()) {
            try {
                events.publishEvent(new SegmentStored(header.getCameraId(), episodes));
            } catch (RuntimeException e) {
                org.slf4j.LoggerFactory.getLogger(SegmentIngest.class)
                        .warn("segment signal failed (camera={}): {}", header.getCameraId(), e.getClass().getSimpleName());
            }
        }
        return first;
    }
}
