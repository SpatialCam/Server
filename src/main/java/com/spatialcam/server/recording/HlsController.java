package com.spatialcam.server.recording;

import java.io.InputStream;
import java.util.List;
import java.util.Optional;

import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

import com.spatialcam.server.auth.CurrentUser;
import com.spatialcam.server.common.NotFoundException;
import com.spatialcam.server.recording.RecordingStore.Segment;
import com.spatialcam.server.storage.ObjectStorage;

import lombok.RequiredArgsConstructor;

/**
 * 체류 전체 영상의 같은 출처 HLS(사용자 결정 12-04 — 서버 프록시, 쿠키 인증, 소유자 격리). USER 만(SecurityConfig 의 /api/events/**).
 *
 * <ul>
 *   <li>GET /api/events/{id}/hls/index.m3u8 — 그 이벤트(체류의 STARTED·ENDED)의 재생 목록. 소유 확인은 가벼운 조회 한 번
 *       ({@link RecordingStore#ownedEpisode}: 내 카메라의 LOITERING) — 아니면 404, 조각이 없어도 404(구분 없음).</li>
 *   <li>GET /api/events/{id}/hls/seg/{runId}/{index}.ts|.m4s — <b>그 이벤트의 체류 창에 연결된 조각만</b>. 카메라 소유만으로는
 *       열지 않는다(같은 카메라의 다른 체류 조각을 이름 추측으로 열지 못하게). 확장자는 그 조각의 형식과 맞아야 한다.
 *       Range(단일 구간) → 206 + Content-Range(fMP4 init·본문을 같은 파일에서 나눠 받는다), 만족 불가 → 416.</li>
 * </ul>
 */
@RestController
@RequestMapping("/api/events/{eventId}/hls")
@RequiredArgsConstructor
public class HlsController {

    static final MediaType M3U8 = MediaType.parseMediaType("application/vnd.apple.mpegurl");

    private final RecordingService recordings;
    private final ObjectStorage storage;

    @GetMapping("/index.m3u8")
    public ResponseEntity<String> playlist(Authentication auth, @PathVariable String eventId) {
        Playback p = owned(auth, eventId);
        return ResponseEntity.ok().contentType(M3U8).cacheControl(CacheControl.noStore()).body(HlsPlaylist.render(p));
    }

    @GetMapping("/seg/{runId}/{file}")
    public ResponseEntity<StreamingResponseBody> segment(Authentication auth, @PathVariable String eventId,
                                                         @PathVariable String runId, @PathVariable String file,
                                                         @RequestHeader(value = HttpHeaders.RANGE, required = false) String range,
                                                         jakarta.servlet.http.HttpServletRequest request) {
        Playback p = owned(auth, eventId);
        Segment s = p.items().stream().map(Playback.Item::segment)
                .filter(x -> x.runId().equals(runId) && file.equals(x.index() + HlsPlaylist.extension(x.contentType())))
                .findFirst().orElseThrow(() -> new NotFoundException("segment not found"));
        String type = HlsPlaylist.responseType(s.contentType()).orElseThrow(() -> new NotFoundException("segment not found"));
        Optional<HlsPlaylist.Span> span = HlsPlaylist.range(range, s.totalBytes());
        if (span.isEmpty()) {
            return ResponseEntity.status(HttpStatus.REQUESTED_RANGE_NOT_SATISFIABLE)
                    .header(HttpHeaders.CONTENT_RANGE, "bytes */" + s.totalBytes()).build();
        }
        long first = span.get().first();
        long last = span.get().last();
        boolean partial = span.get().partial();
        ResponseEntity.BodyBuilder res = ResponseEntity.status(partial ? HttpStatus.PARTIAL_CONTENT : HttpStatus.OK)
                .contentType(MediaType.parseMediaType(type))
                .contentLength(last - first + 1)
                .header(HttpHeaders.ACCEPT_RANGES, "bytes")
                // 로그아웃·사람 삭제 뒤 브라우저 캐시에 영상이 남지 않게(검토 nit — 얼굴 데이터 삭제 요구)
                .cacheControl(CacheControl.noStore());
        if (partial) {
            res.header(HttpHeaders.CONTENT_RANGE, "bytes " + first + "-" + last + "/" + s.totalBytes());
        }
        if ("HEAD".equals(request.getMethod())) {
            return res.build();   // 헤더만 — 스토리지를 열지 않는다
        }
        // 스토리지는 본문을 쓸 때 연다(비동기 전환 전에 실패해 스트림이 새지 않게). 없으면 연결을 끊는 수밖에 없다 — 행이 있으면
        // 오브젝트도 있다는 불변식상 드묾. 비동기 시간 상한은 spring.mvc.async.request-timeout.
        String key = s.objectKey();
        StreamingResponseBody body = out -> {
            try (InputStream src = storage.openRange(key, first, last)
                    .orElseThrow(() -> new java.io.IOException("segment object missing"))) {
                src.transferTo(out);
            }
        };
        return res.body(body);
    }

    /** 내 이벤트이고 재생할 조각이 있으면 그 재생 목록, 아니면 404(없음·남의 것·조각 없음을 구분하지 않는다). 조회 3번. */
    private Playback owned(Authentication auth, String eventId) {
        if (eventId.length() > 128) {
            throw new NotFoundException("recording not found");
        }
        return recordings.forOwnedEvent(CurrentUser.id(auth), eventId)
                .orElseThrow(() -> new NotFoundException("recording not found"));
    }
}
