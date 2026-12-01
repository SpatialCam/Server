package com.spatialcam.server.search;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.Iterator;
import java.util.Optional;

import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.stream.ImageInputStream;
import javax.imageio.stream.MemoryCacheImageInputStream;

/**
 * person crop 좌표 계산 (rag_design 6절, 6-2 계획 A-2) — 순수 함수. 임베딩 서비스는 경계 밖 박스를 422 로 거부하므로
 * (조용히 자르지 않음) 좌표 변환·경계 자르기·생략 판단은 여기서 끝낸다.
 *
 * <ul>
 *   <li>입력: 이벤트 box(원본 프레임 px) + frame_width/height(V8) + 대표 프레임 JPEG 의 실제 크기.</li>
 *   <li>축소 비율 s = 대표 프레임 너비 / frame_width. 엣지는 가로·세로 같은 비율로 축소하고 letterbox 가 없다
 *       (엣지 main.cpp, 1280×720 → 640×360). 그 규칙을 여기서 복제하지 않고 <b>결과로 확인</b>한다: 세로 비율이 2% 넘게
 *       어긋나면 생략(정상이면 반올림 1 px 이하 ≈ 0.3%).</li>
 *   <li>생략: frame_width/height 0(구 엣지·관측 단절), box 없음·크기 0, 자른 뒤 짧은 변 &lt; {@value #MIN_SIDE} px.</li>
 *   <li>대상 이벤트: 대표 프레임과 box 가 <b>같은 분석 프레임</b>인 것만 — LOITERING STARTED(구 엣지 UNSPECIFIED 포함 —
 *       proto 주석상 STARTED), FALL, TRANSIT SETTLED. LOITERING ENDED·TRANSIT EXITED_FRAME 은 box = 마지막 관측,
 *       대표 프레임 = 판정 시점(수 초 뒤)이라 주체가 화면에 없을 수 있다(엣지 확인 2026-12-01) → 생략, frame 벡터만.
 *       TRANSIT end 미지정(구 엣지)도 시점을 모르니 생략.</li>
 * </ul>
 */
final class ImageCrop {

    /** 자른 박스의 짧은 변 하한(px) — 이보다 작으면 CLIP 입력(224 px)으로 늘렸을 때 정보가 없다. */
    static final int MIN_SIDE = 32;
    /** 가로·세로 축소 비율의 허용 차이(상대값). */
    static final double MAX_SCALE_MISMATCH = 0.02;

    static final int LOITERING = 1;
    static final int FALL = 2;
    static final int TRANSIT = 3;

    /** 이미지 좌표 박스(px). */
    record Box(int x, int y, int w, int h) {
        int[] toArray() {
            return new int[] {x, y, w, h};
        }
    }

    record Size(int width, int height) {
    }

    private ImageCrop() {
    }

    /**
     * JPEG 헤더만 읽어 크기(전체 디코딩 없음). JPEG 가 아니거나 헤더가 깨졌으면(IOException) empty — 다시 해도 같은 결과.
     * 메모리 스트림을 직접 만든다 — {@code ImageIO.createImageInputStream} 은 설정(ImageIO.setUseCache 기본 true)에 따라
     * 임시 파일 캐시를 만들 수 있다(대표 프레임마다 디스크 쓰기, 임시 디렉터리 문제 시 실패).
     *
     * @throws RuntimeException 리더 자체의 예기치 못한 오류 — 이 파일이 영원히 그렇다는 근거가 없으므로 호출한 쪽이 skip 이 아니라
     *                          재시도 가능한 실패로 센다
     */
    static Optional<Size> jpegSize(byte[] jpeg) {
        if (jpeg == null || jpeg.length == 0) {
            return Optional.empty();
        }
        try (ImageInputStream in = new MemoryCacheImageInputStream(new ByteArrayInputStream(jpeg))) {
            Iterator<ImageReader> readers = ImageIO.getImageReadersByFormatName("jpeg");
            if (!readers.hasNext()) {
                return Optional.empty();
            }
            ImageReader reader = readers.next();
            try {
                reader.setInput(in, true, true);
                int w = reader.getWidth(0);
                int h = reader.getHeight(0);
                return w > 0 && h > 0 ? Optional.of(new Size(w, h)) : Optional.empty();
            } finally {
                reader.dispose();
            }
        } catch (IOException e) {
            return Optional.empty();
        }
    }

    /**
     * 이 이벤트의 대표 프레임에서 주체를 잘라도 되는가 — box 와 대표 프레임이 같은 프레임인 종류만.
     *
     * @param phase      payload phase (proto enum 이름 또는 숫자 문자열), Loitering 이 아니면 무시
     * @param transitEnd payload end (proto enum 이름 또는 숫자 문자열), Transit 이 아니면 무시
     */
    static boolean sameFrame(int type, String phase, String transitEnd) {
        return switch (type) {
            case FALL -> true;
            case LOITERING -> JdbcRenderInputStore.phase(phase) == RenderInput.Phase.STARTED;
            case TRANSIT -> JdbcRenderInputStore.transitEnd(transitEnd) == RenderInput.TransitEnd.SETTLED;
            default -> false;
        };
    }

    /**
     * 원본 프레임 box → 대표 프레임 좌표의 crop 박스. 생략 조건(위)이면 empty.
     *
     * @param box     원본 프레임 px {x, y, w, h} (null 가능)
     * @param frameW  원본 프레임 너비(0 = 모름)
     * @param frameH  원본 프레임 높이(0 = 모름)
     * @param keyframe 대표 프레임 실제 크기
     */
    static Optional<Box> personBox(int[] box, int frameW, int frameH, Size keyframe) {
        if (box == null || box.length != 4 || frameW <= 0 || frameH <= 0 || keyframe == null
                || box[2] <= 0 || box[3] <= 0) {
            return Optional.empty();
        }
        double sx = (double) keyframe.width() / frameW;
        double sy = (double) keyframe.height() / frameH;
        if (Math.abs(sy - sx) / sx > MAX_SCALE_MISMATCH) {
            return Optional.empty();   // 비율 유지 축소가 아님 — 좌표를 믿을 수 없다
        }
        int x0 = clamp((int) Math.floor(box[0] * sx), keyframe.width());
        int y0 = clamp((int) Math.floor(box[1] * sx), keyframe.height());
        int x1 = clamp((int) Math.ceil((box[0] + (long) box[2]) * sx), keyframe.width());
        int y1 = clamp((int) Math.ceil((box[1] + (long) box[3]) * sx), keyframe.height());
        int w = x1 - x0;
        int h = y1 - y0;
        if (Math.min(w, h) < MIN_SIDE) {
            return Optional.empty();
        }
        return Optional.of(new Box(x0, y0, w, h));
    }

    private static int clamp(int v, int max) {
        return Math.max(0, Math.min(v, max));
    }
}
