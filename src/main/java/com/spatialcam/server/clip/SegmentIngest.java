package com.spatialcam.server.clip;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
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
    private final org.springframework.transaction.support.TransactionTemplate tx;

    static boolean isSegment(ClipHeader h) {
        return !h.getRecordingRunId().isEmpty();
    }

    /** run_id·episode_id 길이 상한(이벤트 id 와 같다, Proto 79c3240). */
    static final int MAX_ID_LENGTH = 128;
    private static final java.util.regex.Pattern RUN_SUFFIX = java.util.regex.Pattern.compile("[0-9]+-r[0-9]+");

    /**
     * INVALID_ARGUMENT 사유, 없으면 empty. 접두어 검사(PERMISSION_DENIED)는 수신기가 먼저 한다 — 여기서는 그 뒤의 형식:
     * run_id = "&lt;인증된 camera_id&gt;-" + ^[0-9]+-r[0-9]+$, run_id·episode_id 는 128 자 이하 ASCII(키·경로에 그대로 쓰이므로 —
     * '/', '..', 제어 문자가 들어올 길이 없다). 검토 후속(281877a) 1·2: init 은 uint32 라 부호 없이 비교한다.
     */
    static Optional<String> invalid(ClipHeader h) {
        String run = h.getRecordingRunId();
        if (!asciiWithin(run)) {
            return Optional.of("recording_run_id must be ASCII and at most " + MAX_ID_LENGTH + " characters");
        }
        String camera = h.getCameraId() + "-";
        if (!run.startsWith(camera) || !RUN_SUFFIX.matcher(run.substring(camera.length())).matches()) {
            return Optional.of("recording_run_id must be <camera_id>-<process_start_ms>-r<seq>");
        }
        for (String ep : h.getEpisodeIdsList()) {
            if (!asciiWithin(ep)) {
                return Optional.of("episode_ids must be ASCII and at most " + MAX_ID_LENGTH + " characters");
            }
        }
        if (h.getSegmentIndex() < 0) {
            return Optional.of("segment_index must be >= 0, got " + h.getSegmentIndex());
        }
        if (!h.getEventId().equals(h.getRecordingRunId() + "-s" + h.getSegmentIndex())) {
            return Optional.of("segment event_id must be <recording_run_id>-s<segment_index>");
        }
        if (h.getEndWallMs() <= h.getStartWallMs()) {
            return Optional.of("segment end_wall_ms must be after start_wall_ms");
        }
        if (Integer.toUnsignedLong(h.getSegmentInitSize()) >= h.getTotalBytes()) {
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

    /**
     * 엣지가 정하는 식별자(run_id·episode_id)의 공통 형식 — {@link #MAX_ID_LENGTH} 자 이하 printable ASCII(0x20–0x7e). 키·경로·신호
     * 묶음 키에 그대로 쓰인다. 이벤트 경로(EdgeEventGrpcService)는 벗어나면 체류 신호만 건너뛴다.
     */
    public static boolean asciiWithin(String id) {
        return id.length() <= MAX_ID_LENGTH && id.chars().allMatch(c -> c >= 0x20 && c < 0x7f);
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

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(SegmentIngest.class);

    /** init 뒤 첫 box 로 받아들이는 것 — 실제 엣지(3a3f902)는 styp 없이 moof 로 시작한다(12-05 실수신). */
    static final Set<String> BODY_BOXES = Set.of("moof", "styp");

    /**
     * fMP4 조각의 가벼운 형식 확인(사용자 결정 12-05: 로그만 — 거부하지 않고, 스키마도 바꾸지 않는다). 재생 목록의 EXT-X-MAP·BYTERANGE 는
     * segment_init_size 를 그대로 믿으므로, 그 값이 실제 파일과 어긋나면 수신은 성공해도 재생만 깨진다 — 그것을 서버 로그에서 찾을 수
     * 있게 한다. 확인: 0 위치 box = ftyp, segment_init_size 위치 box = moof 또는 styp. 파일 앞 8 바이트와 init 위치 8 바이트만 읽는다.
     *
     * @return 어긋남 설명(기대·실제 box 이름만 — 파일 바이트는 넣지 않는다), 맞으면 empty
     */
    static Optional<String> fmp4Mismatch(Path file, long initSize) {
        try (FileChannel ch = FileChannel.open(file, StandardOpenOption.READ)) {
            String head = boxType(ch, 0);
            if (!"ftyp".equals(head)) {
                return Optional.of("expected ftyp at 0, got " + describe(head));
            }
            if (initSize + 8 > ch.size()) {
                return Optional.of("segment_init_size " + initSize + " leaves no box header before end (" + ch.size() + " bytes)");
            }
            String body = boxType(ch, initSize);
            if (!BODY_BOXES.contains(body)) {
                return Optional.of("expected moof or styp at segment_init_size " + initSize + ", got " + describe(body));
            }
            return Optional.empty();
        } catch (IOException e) {
            return Optional.of("could not read staged segment: " + e.getClass().getSimpleName());
        }
    }

    /** box 헤더(크기 4 + 종류 4)의 종류 4 바이트, 8 바이트를 못 읽으면 null. */
    private static String boxType(FileChannel ch, long at) throws IOException {
        ByteBuffer b = ByteBuffer.allocate(8);
        while (b.hasRemaining()) {
            if (ch.read(b, at + b.position()) < 0) {
                return null;
            }
        }
        return new String(b.array(), 4, 4, java.nio.charset.StandardCharsets.ISO_8859_1);
    }

    /** 로그에 쓸 box 이름 — 영문·숫자 4 글자(box 종류 모양)일 때만 그대로, 아니면 바이트를 내지 않고 "no box type". */
    private static String describe(String type) {
        if (type == null) {
            return "end of file";
        }
        return type.chars().allMatch(c -> (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9'))
                ? "'" + type + "'" : "no box type";
    }

    /**
     * @param header 검증을 통과한 조각 헤더(total_bytes = 파일 크기 확인됨)
     * @return true = 최초 수신, false = 재전송
     */
    public boolean commit(ClipHeader header, Path staged) {
        if (FMP4.equals(header.getContentType())) {
            fmp4Mismatch(staged, Integer.toUnsignedLong(header.getSegmentInitSize())).ifPresent(why -> log.warn(
                    "fMP4 segment layout mismatch (camera={}, run={}, index={}): {} — stored anyway, playback may break",
                    header.getCameraId(), header.getRecordingRunId(), header.getSegmentIndex(), why));
        }
        String contentType = header.getContentType().isBlank() ? "application/octet-stream" : header.getContentType();
        String objectKey = "segments/" + header.getCameraId().replace('/', '_') + "/" + header.getRecordingRunId() + "/"
                + header.getSegmentIndex() + extensionOf(contentType);
        List<String> episodes = episodeIds(header);
        // 주의(용량): 이 트랜잭션은 storage.put 동안 DB 연결을 잡는다. 카메라 여러 대 + 느린 S3 면 Hikari 풀(connection-timeout 1 s)이
        // 마를 수 있다 — 지금은 카메라 1대라 문제없다. 늘어나면 put 을 잠금 밖으로 빼고 GC 쪽을 재확인 방식으로 바꾸거나 풀을 키운다.
        // GC 와 같은 (카메라, run) 잠금 안에서 put → upsert: GC 가 판정과 삭제 사이에 방금 받은 오브젝트를 지우거나, 행 없는 오브젝트·
        // 오브젝트 없는 행을 남기지 않게(검토 dd29aa3 S1). 잠금은 이 run 의 조각끼리만 겹친다(엣지는 run 마다 순서대로 보낸다).
        boolean first = Boolean.TRUE.equals(tx.execute(status -> {
            segments.lockRun(header.getCameraId(), header.getRecordingRunId());
            storage.put(objectKey, staged, contentType);
            return segments.upsert(new SegmentRecord(header.getCameraId(), header.getRecordingRunId(),
                    header.getSegmentIndex(), header.getStartWallMs(), header.getEndWallMs(), segmentEnd(header), contentType,
                    header.getSegmentInitSize(), header.getTotalBytes(), header.getTruncated(), objectKey, episodes));
        }));
        // 피드의 recording(재생 정보)이 바뀌었다 — 부가 기능이라 실패해도 ack 를 막지 않는다
        if (!episodes.isEmpty()) {
            try {
                events.publishEvent(new SegmentStored(header.getCameraId(), episodes));
            } catch (RuntimeException e) {
                log.warn("segment signal failed (camera={}): {}", header.getCameraId(), e.getClass().getSimpleName());
            }
        }
        return first;
    }
}
