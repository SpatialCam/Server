package com.spatialcam.server.search;

import static org.assertj.core.api.Assertions.assertThat;

import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;

import javax.imageio.ImageIO;

import org.junit.jupiter.api.Test;

import com.spatialcam.server.search.ImageCrop.Box;
import com.spatialcam.server.search.ImageCrop.Size;

/** person crop 좌표 계산(rag_design 6절) — 엣지 기본 1280×720 → 대표 프레임 640×360(s = 0.5). */
class ImageCropTests {

    static final Size KEYFRAME = new Size(640, 360);

    @Test
    void jpegSizeIsReadFromTheHeader() throws IOException {
        assertThat(ImageCrop.jpegSize(jpeg(640, 360))).contains(new Size(640, 360));
        assertThat(ImageCrop.jpegSize(jpeg(123, 45))).contains(new Size(123, 45));
    }

    @Test
    void nonJpegOrEmptyHasNoSize() throws IOException {
        assertThat(ImageCrop.jpegSize(new byte[] {1, 2, 3, 4})).isEmpty();
        assertThat(ImageCrop.jpegSize(new byte[0])).isEmpty();
        assertThat(ImageCrop.jpegSize(null)).isEmpty();
        ByteArrayOutputStream png = new ByteArrayOutputStream();
        ImageIO.write(new BufferedImage(10, 10, BufferedImage.TYPE_INT_RGB), "png", png);
        assertThat(ImageCrop.jpegSize(png.toByteArray())).isEmpty();
    }

    /** 잘린 JPEG(SOI 직후·헤더 중간에서 끊김) — 헤더를 못 읽으면 empty(skip), 예외로 새지 않는다. */
    @Test
    void truncatedJpegHasNoSize() throws IOException {
        byte[] full = jpeg(640, 360);
        assertThat(ImageCrop.jpegSize(java.util.Arrays.copyOf(full, 2))).isEmpty();
        assertThat(ImageCrop.jpegSize(java.util.Arrays.copyOf(full, 20))).isEmpty();
        assertThat(ImageCrop.jpegSize(java.util.Arrays.copyOf(full, full.length / 2)))
                .contains(new Size(640, 360));                                         // 헤더(SOF)가 남아 있으면 크기는 읽힌다
    }

    @Test
    void boxIsScaledByTheKeyframeRatio() {
        assertThat(ImageCrop.personBox(new int[] {200, 100, 300, 500}, 1280, 720, KEYFRAME))
                .contains(new Box(100, 50, 150, 250));
        // 홀수 좌표: 시작은 내림(100.5 → 100), 끝은 올림(사람을 잘라내지 않는 쪽으로) — 끝 x = 502 × 0.5 = 251
        assertThat(ImageCrop.personBox(new int[] {201, 101, 301, 501}, 1280, 720, KEYFRAME))
                .contains(new Box(100, 50, 151, 251));
        // 끝이 정수가 아니면 올림: 끝 x = 503 × 0.5 = 251.5 → 252
        assertThat(ImageCrop.personBox(new int[] {201, 101, 302, 502}, 1280, 720, KEYFRAME))
                .contains(new Box(100, 50, 152, 252));
        // 축소 없음(같은 해상도)도 그대로
        assertThat(ImageCrop.personBox(new int[] {10, 20, 100, 200}, 640, 360, KEYFRAME))
                .contains(new Box(10, 20, 100, 200));
    }

    @Test
    void boxIsClippedToTheImage() {
        // 엣지 box 가 프레임 밖으로 조금 나간 경우 — 서비스는 경계 밖을 422 로 거부하므로 여기서 자른다
        assertThat(ImageCrop.personBox(new int[] {-40, -20, 400, 800}, 1280, 720, KEYFRAME))
                .contains(new Box(0, 0, 180, 360));
        assertThat(ImageCrop.personBox(new int[] {1100, 600, 400, 400}, 1280, 720, KEYFRAME))
                .contains(new Box(550, 300, 90, 60));
    }

    @Test
    void tooSmallAfterScalingIsSkipped() {
        // 짧은 변 62 px → 31 px (< 32)
        assertThat(ImageCrop.personBox(new int[] {0, 0, 62, 400}, 1280, 720, KEYFRAME)).isEmpty();
        // 64 px → 32 px 는 통과(경계 포함)
        assertThat(ImageCrop.personBox(new int[] {0, 0, 64, 400}, 1280, 720, KEYFRAME))
                .contains(new Box(0, 0, 32, 200));
        // 거의 전부 화면 밖이라 잘린 뒤 작아짐
        assertThat(ImageCrop.personBox(new int[] {1270, 0, 300, 700}, 1280, 720, KEYFRAME)).isEmpty();
    }

    @Test
    void unknownFrameSizeOrMissingBoxIsSkipped() {
        assertThat(ImageCrop.personBox(new int[] {200, 100, 300, 500}, 0, 0, KEYFRAME)).isEmpty();   // 구 엣지·관측 단절
        assertThat(ImageCrop.personBox(null, 1280, 720, KEYFRAME)).isEmpty();
        assertThat(ImageCrop.personBox(new int[] {200, 100, 0, 500}, 1280, 720, KEYFRAME)).isEmpty();
        assertThat(ImageCrop.personBox(new int[] {200, 100, 300, 500}, 1280, 720, null)).isEmpty();
    }

    @Test
    void nonUniformScalingIsSkipped() {
        // 대표 프레임이 4:3 — 엣지가 비율 유지 축소가 아니면 좌표를 믿을 수 없다(2% 문턱)
        assertThat(ImageCrop.personBox(new int[] {200, 100, 300, 500}, 1280, 720, new Size(640, 480))).isEmpty();
        // 반올림 1 px 차이(0.3%)는 정상
        assertThat(ImageCrop.personBox(new int[] {200, 100, 300, 500}, 1280, 720, new Size(640, 361))).isPresent();
    }

    @Test
    void onlyEventsWhoseKeyframeIsTheDecisionFrameAreCropped() {
        assertThat(ImageCrop.sameFrame(ImageCrop.FALL, null, null)).isTrue();
        assertThat(ImageCrop.sameFrame(ImageCrop.LOITERING, "LOITERING_PHASE_STARTED", null)).isTrue();
        assertThat(ImageCrop.sameFrame(ImageCrop.LOITERING, null, null)).isTrue();            // 구 엣지 UNSPECIFIED = STARTED
        assertThat(ImageCrop.sameFrame(ImageCrop.LOITERING, "LOITERING_PHASE_ENDED", null)).isFalse();
        assertThat(ImageCrop.sameFrame(ImageCrop.LOITERING, "2", null)).isFalse();             // 숫자로 저장된 ENDED
        assertThat(ImageCrop.sameFrame(ImageCrop.TRANSIT, null, "TRANSIT_END_SETTLED")).isTrue();
        assertThat(ImageCrop.sameFrame(ImageCrop.TRANSIT, null, "TRANSIT_END_EXITED_FRAME")).isFalse();
        assertThat(ImageCrop.sameFrame(ImageCrop.TRANSIT, null, null)).isFalse();             // 구 엣지 — 시점 모름
        assertThat(ImageCrop.sameFrame(4, null, null)).isFalse();                              // UNKNOWN_DETECTED
    }

    private static byte[] jpeg(int w, int h) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB), "jpeg", out);
        return out.toByteArray();
    }
}
