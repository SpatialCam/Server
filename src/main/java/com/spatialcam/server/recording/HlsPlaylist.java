package com.spatialcam.server.recording;

import java.util.Locale;
import java.util.Optional;

import com.spatialcam.server.recording.RecordingStore.Segment;

/**
 * 체류 재생 목록(HLS media playlist) 문자열과 조각 경로 규칙. 요청마다 만든다(늦은 조각·ENDED 를 바로 반영 — 상태 없음).
 *
 * <ul>
 *   <li>URI 는 상대 경로 "seg/&lt;run_id&gt;/&lt;index&gt;.ts|.m4s" — 재생 목록이 /api/events/{id}/hls/index.m3u8 이라 같은 출처·같은
 *       이벤트 아래로 풀린다(쿠키 인증, 이벤트 단위 소유 확인). run_id 는 수신 때 형식을 검사한 ASCII 라 그대로 쓴다.</li>
 *   <li>run 사이·index 가 빠진 곳·형식이 바뀌는 곳은 EXT-X-DISCONTINUITY. fMP4 는 그 자리(와 첫 조각)마다 EXT-X-MAP 을 다시 쓴다:
 *       init 은 조각 파일 앞부분의 BYTERANGE, 조각 본문은 EXT-X-BYTERANGE(Proto 85ac1eb segment_init_size).</li>
 *   <li>TARGETDURATION = ceil(가장 긴 조각), EXT-X-START = 체류 창 시작(inSec), 다 끝났으면 EXT-X-ENDLIST(아니면 라이브 목록 —
 *       hls.js 가 다시 받는다).</li>
 *   <li>전제: 같은 키 재전송은 같은 내용이다(엣지 스풀 재시도). fMP4 BYTERANGE 는 행 값(init·total)에 기대므로, 재전송 중 오브젝트만
 *       바뀌고 행 갱신이 실패한 드문 경우에는 그 조각이 다음 재전송까지 어긋날 수 있다.</li>
 * </ul>
 */
public final class HlsPlaylist {

    public static final String TS = "video/mp2t";
    public static final String FMP4 = "video/mp4";

    private HlsPlaylist() {
    }

    public static String render(Playback p) {
        StringBuilder m = new StringBuilder(256 + p.items().size() * 80);
        m.append("#EXTM3U\n#EXT-X-VERSION:7\n");
        m.append("#EXT-X-TARGETDURATION:").append(p.targetDurationSec()).append('\n');
        m.append("#EXT-X-MEDIA-SEQUENCE:0\n#EXT-X-INDEPENDENT-SEGMENTS\n");
        if (p.live()) {
            // 녹화 중: 조각은 뒤에만 붙는다(첫 빈 index 직전까지만 내므로). EXT-X-START 는 넣지 않는다 — hls.js·Safari 가 라이브 끝보다
            // 먼저 따르는데, 진행 중 체류는 라이브 끝 근처에서 재생하고 "처음부터 보기"(inSec)는 화면이 한다(사용자 결정 12-04)
            m.append("#EXT-X-PLAYLIST-TYPE:EVENT\n");
        } else {
            m.append("#EXT-X-START:TIME-OFFSET=").append(num(p.inSec())).append(",PRECISE=YES\n");
        }
        String previousType = null;
        for (int i = 0; i < p.items().size(); i++) {
            Playback.Item item = p.items().get(i);
            Segment s = item.segment();
            boolean typeChanged = previousType != null && !previousType.equals(s.contentType());
            boolean cut = item.discontinuity() || typeChanged;
            if (cut) {
                m.append("#EXT-X-DISCONTINUITY\n");
            }
            String uri = uri(s);
            if (FMP4.equals(s.contentType()) && (i == 0 || cut)) {
                m.append("#EXT-X-MAP:URI=\"").append(uri).append("\",BYTERANGE=\"").append(s.initSize()).append("@0\"\n");
            }
            m.append("#EXTINF:").append(num(item.durationSec())).append(",\n");
            if (FMP4.equals(s.contentType())) {
                m.append("#EXT-X-BYTERANGE:").append(s.totalBytes() - s.initSize()).append('@').append(s.initSize()).append('\n');
            }
            m.append(uri).append('\n');
            previousType = s.contentType();
        }
        if (!p.live()) {
            m.append("#EXT-X-ENDLIST\n");
        }
        return m.toString();
    }

    static String uri(Segment s) {
        return "seg/" + java.net.URLEncoder.encode(s.runId(), java.nio.charset.StandardCharsets.UTF_8) + "/" + s.index()
                + extension(s.contentType());
    }

    /** 경로 확장자 — run(조각)의 content_type 으로 정한다. 재생 목록에 들어가는 것은 이 둘뿐(Playback.PLAYABLE). */
    public static String extension(String contentType) {
        return FMP4.equals(contentType) ? ".m4s" : ".ts";
    }

    /**
     * 응답 Content-Type — 저장값을 그대로 쓰지 않고 허용 목록으로(엣지가 정한 문자열이 응답 헤더로 나가지 않게).
     */
    public static Optional<String> responseType(String storedContentType) {
        return TS.equals(storedContentType) || FMP4.equals(storedContentType)
                ? Optional.of(storedContentType) : Optional.empty();
    }

    private static String num(double v) {
        return String.format(Locale.ROOT, "%.3f", v);
    }

    /** 보낼 구간 [first, last]. partial = Range 요청을 따랐다(206 + Content-Range), 아니면 전체(200). */
    public record Span(long first, long last, boolean partial) {
    }

    /**
     * Range 헤더(단일 구간) → 보낼 구간. 헤더 없음·여러 구간·형식 오류는 전체(RFC 9110: 무시해도 된다),
     * 만족할 수 없는 구간은 empty(→ 416).
     */
    public static Optional<Span> range(String header, long size) {
        Span whole = new Span(0, size - 1, false);
        if (header == null || !header.startsWith("bytes=") || header.contains(",")) {
            return Optional.of(whole);
        }
        String spec = header.substring(6).trim();
        int dash = spec.indexOf('-');
        if (dash < 0) {
            return Optional.of(whole);
        }
        try {
            String a = spec.substring(0, dash).trim();
            String b = spec.substring(dash + 1).trim();
            if (a.isEmpty()) {                       // bytes=-N : 끝 N 바이트
                long n = Long.parseLong(b);
                if (n < 0) {
                    return Optional.of(whole);       // "bytes=--5" — 문법 오류는 무시(RFC 9110)
                }
                return n == 0 ? Optional.empty() : Optional.of(new Span(Math.max(0, size - n), size - 1, true));
            }
            long first = Long.parseLong(a);
            long lastAsked = b.isEmpty() ? Long.MAX_VALUE : Long.parseLong(b);
            if (first < 0 || lastAsked < first) {
                return Optional.of(whole);           // first > last — 유효하지 않은 range-spec 은 무시
            }
            if (first >= size) {
                return Optional.empty();             // 만족할 수 없음 → 416
            }
            long last = Math.min(lastAsked, size - 1);
            return Optional.of(new Span(first, last, true));
        } catch (NumberFormatException e) {
            return Optional.of(whole);
        }
    }
}
