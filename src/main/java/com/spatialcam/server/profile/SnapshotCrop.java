package com.spatialcam.server.profile;

import com.spatialcam.server.common.InvalidRequestException;

/**
 * 대표 사진 위의 원형 영역(V20): 사진 크기에 대한 정규화 사각형. 화면이 이 사각형에 내접하는 원으로 잘라 보인다 — 서버는 정사각
 * 여부를 보지 않는다(사진 비율을 모르므로).
 *
 * <p>규칙(대시보드 계약 12-04): 모두 유한, x·y ≥ 0, w·h ≥ {@value #MIN_SIZE}, x + w ≤ 1, y + h ≤ 1. 경계는 {@value #EPS} 여유
 * (부동소수 반올림으로 1.0000001 이 되는 경우).
 */
public record SnapshotCrop(double x, double y, double w, double h) {

    static final double MIN_SIZE = 0.05;
    static final double EPS = 1e-6;

    /** 요청 값 검사 — 어기면 400. */
    public static SnapshotCrop checked(Double x, Double y, Double w, Double h) {
        if (x == null || y == null || w == null || h == null) {
            throw new InvalidRequestException("crop needs x, y, w and h");
        }
        if (!Double.isFinite(x) || !Double.isFinite(y) || !Double.isFinite(w) || !Double.isFinite(h)) {
            throw new InvalidRequestException("crop values must be finite numbers");
        }
        if (x < -EPS || y < -EPS) {
            throw new InvalidRequestException("crop x and y must be >= 0");
        }
        if (w < MIN_SIZE - EPS || h < MIN_SIZE - EPS) {
            throw new InvalidRequestException("crop w and h must be >= " + MIN_SIZE);
        }
        if (x + w > 1 + EPS || y + h > 1 + EPS) {
            throw new InvalidRequestException("crop must stay inside the photo (x + w <= 1, y + h <= 1)");
        }
        // 여유(EPS) 안의 경계 넘침은 저장 전에 [0, 1] 안으로 — 저장값·응답은 항상 사진 안(검토 N-1)
        double cx = Math.min(Math.max(x, 0), 1);
        double cy = Math.min(Math.max(y, 0), 1);
        return new SnapshotCrop(cx, cy, Math.min(w, 1 - cx), Math.min(h, 1 - cy));
    }
}
