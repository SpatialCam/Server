package com.spatialcam.server.clip;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 수신 fMP4 배치 확인(사용자 결정 12-05: WARN 로그만) — 0 위치 ftyp, segment_init_size 위치 moof 또는 styp. 설명에는 box 이름만 들어가고
 * 파일 바이트는 들어가지 않는다.
 */
class SegmentFmp4CheckTests {

    @TempDir
    Path dir;

    @Test
    void edgeLayoutWithMoofOrStypAfterInitPasses() throws IOException {
        assertThat(SegmentIngest.fmp4Mismatch(file(661, "moof", 5000), 661)).isEmpty();   // 실제 엣지(styp 없음, 12-05)
        assertThat(SegmentIngest.fmp4Mismatch(file(828, "styp", 5000), 828)).isEmpty();   // ffmpeg hls fmp4
    }

    @Test
    void wrongInitSizeOrBrokenHeadIsDescribedByBoxNamesOnly() throws IOException {
        Path f = file(661, "moof", 5000);
        assertThat(SegmentIngest.fmp4Mismatch(f, 662)).contains("expected moof or styp at segment_init_size 662, got no box type");
        assertThat(SegmentIngest.fmp4Mismatch(f, 24)).contains("expected moof or styp at segment_init_size 24, got 'moov'");

        Path noFtyp = Files.write(dir.resolve("raw.m4s"), new byte[2000]);
        assertThat(SegmentIngest.fmp4Mismatch(noFtyp, 800)).contains("expected ftyp at 0, got no box type");

        assertThat(SegmentIngest.fmp4Mismatch(f, 4995)).contains("segment_init_size 4995 leaves no box header before end (5000 bytes)");
        assertThat(SegmentIngest.fmp4Mismatch(Files.write(dir.resolve("tiny.m4s"), new byte[3]), 1))
                .contains("expected ftyp at 0, got end of file");
    }

    @Test
    void unreadableFileIsReportedNotThrown() {
        assertThat(SegmentIngest.fmp4Mismatch(dir.resolve("missing.m4s"), 10))
                .contains("could not read staged segment: NoSuchFileException");
    }

    /** ftyp(24) + moov(init − 24) + 본문 box(나머지) — box 크기는 맞게 적는다. */
    private Path file(int init, String bodyBox, int total) throws IOException {
        byte[] b = new byte[total];
        box(b, 0, 24, "ftyp");
        box(b, 24, init - 24, "moov");
        box(b, init, total - init, bodyBox);
        return Files.write(dir.resolve(bodyBox + init + ".m4s"), b);
    }

    private static void box(byte[] file, int at, int size, String type) {
        file[at] = (byte) (size >>> 24);
        file[at + 1] = (byte) (size >>> 16);
        file[at + 2] = (byte) (size >>> 8);
        file[at + 3] = (byte) size;
        System.arraycopy(type.getBytes(StandardCharsets.US_ASCII), 0, file, at + 4, 4);
    }
}
