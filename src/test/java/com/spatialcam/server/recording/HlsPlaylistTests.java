package com.spatialcam.server.recording;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.spatialcam.server.recording.RecordingStore.Segment;

/** 재생 목록 문자열(HLS)과 Range 해석. */
class HlsPlaylistTests {

    static final long T = 1_000_000_000L;

    @Test
    void endedTsStayHasStartDiscontinuityAndEndlist() {
        Playback p = new Playback("ep", List.of(
                new Playback.Item(ts("cam-1-5-r1", 0, 0, 10_000), false),
                new Playback.Item(ts("cam-1-5-r1", 2, 20_000, 30_500), true)), false, 1.5, 12.0, 11);

        assertThat(HlsPlaylist.render(p)).isEqualTo("""
                #EXTM3U
                #EXT-X-VERSION:7
                #EXT-X-TARGETDURATION:11
                #EXT-X-MEDIA-SEQUENCE:0
                #EXT-X-INDEPENDENT-SEGMENTS
                #EXT-X-START:TIME-OFFSET=1.500,PRECISE=YES
                #EXTINF:10.000,
                seg/cam-1-5-r1/0.ts
                #EXT-X-DISCONTINUITY
                #EXTINF:10.500,
                seg/cam-1-5-r1/2.ts
                #EXT-X-ENDLIST
                """);
    }

    /** fMP4: 첫 조각과 끊김마다 EXT-X-MAP(init BYTERANGE), 조각마다 본문 BYTERANGE. 녹화 중이면 ENDLIST 없음. */
    @Test
    void liveFragmentedMp4UsesMapAndByteRanges() {
        Playback p = new Playback("ep", List.of(
                new Playback.Item(mp4("cam-1-5-r1", 0, 0), false),
                new Playback.Item(mp4("cam-1-5-r1", 1, 10_000), false),
                new Playback.Item(mp4("cam-1-6-r1", 0, 50_000), true)), true, 2.0, null, 11);

        String m = HlsPlaylist.render(p);
        // 녹화 중: START 없음(라이브 끝 근처 재생 — 처음부터 보기는 화면이 inSec 으로), PLAYLIST-TYPE EVENT
        assertThat(m).doesNotContain("EXT-X-ENDLIST").doesNotContain("EXT-X-START").contains("#EXT-X-PLAYLIST-TYPE:EVENT\n");
        assertThat(m.split("#EXT-X-MAP:", -1)).hasSize(3);   // 첫 조각 + 끊김 뒤
        assertThat(m).contains("#EXT-X-MAP:URI=\"seg/cam-1-5-r1/0.m4s\",BYTERANGE=\"662@0\"\n#EXTINF:10.000,\n"
                + "#EXT-X-BYTERANGE:9338@662\nseg/cam-1-5-r1/0.m4s\n#EXTINF:10.000,\n#EXT-X-BYTERANGE:9338@662\nseg/cam-1-5-r1/1.m4s\n"
                + "#EXT-X-DISCONTINUITY\n#EXT-X-MAP:URI=\"seg/cam-1-6-r1/0.m4s\",BYTERANGE=\"662@0\"\n");
    }

    @Test
    void rangeHeaderParsing() {
        assertThat(HlsPlaylist.range(null, 100)).hasValue(new HlsPlaylist.Span(0, 99, false));
        assertThat(HlsPlaylist.range("bytes=10-19", 100)).hasValue(new HlsPlaylist.Span(10, 19, true));
        assertThat(HlsPlaylist.range("bytes=90-", 100)).hasValue(new HlsPlaylist.Span(90, 99, true));
        assertThat(HlsPlaylist.range("bytes=50-500", 100)).hasValue(new HlsPlaylist.Span(50, 99, true));
        assertThat(HlsPlaylist.range("bytes=-30", 100)).hasValue(new HlsPlaylist.Span(70, 99, true));
        assertThat(HlsPlaylist.range("bytes=0-1,5-6", 100)).hasValue(new HlsPlaylist.Span(0, 99, false));
        assertThat(HlsPlaylist.range("bytes=x-y", 100)).hasValue(new HlsPlaylist.Span(0, 99, false));
        assertThat(HlsPlaylist.range("bytes=--5", 100)).hasValue(new HlsPlaylist.Span(0, 99, false));
        assertThat(HlsPlaylist.range("bytes=20-10", 100)).hasValue(new HlsPlaylist.Span(0, 99, false));
        assertThat(HlsPlaylist.range("bytes=100-", 100)).isEmpty();
        assertThat(HlsPlaylist.range("bytes=-0", 100)).isEmpty();
    }

    @Test
    void endedListAlwaysStartsAtInSecAndRunIdIsEncoded() {
        Playback p = new Playback("ep", List.of(new Playback.Item(ts("cam:1-5-r1", 0, 0, 10_000), false)), false, 0, 10.0, 11);
        assertThat(HlsPlaylist.render(p)).contains("#EXT-X-START:TIME-OFFSET=0.000,PRECISE=YES\n", "seg/cam%3A1-5-r1/0.ts\n")
                .doesNotContain("PLAYLIST-TYPE");
    }

    @Test
    void responseTypeIsAllowListed() {
        assertThat(HlsPlaylist.responseType("video/mp2t")).hasValue("video/mp2t");
        assertThat(HlsPlaylist.responseType("text/html")).isEmpty();
    }

    private static Segment ts(String run, int index, long from, long to) {
        return new Segment(run, index, T + from, T + to, 1, "video/mp2t", 0, 1000, "k", Instant.EPOCH);
    }

    private static Segment mp4(String run, int index, long from) {
        return new Segment(run, index, T + from, T + from + 10_000, 1, "video/mp4", 662, 10_000, "k", Instant.EPOCH);
    }
}
