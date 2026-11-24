package com.spatialcam.server.profile;

import java.util.List;

/**
 * Re-ID 임베딩 대표값 계산.
 *
 * <p>여러 Unknown 을 한 사람으로 묶을 때 프로필의 대표 벡터 = 각 임베딩을 단위벡터로 맞춘 뒤 더하고
 * 다시 정규화한 "평균 방향". 엣지 갤러리가 cos 유사도(단위벡터 내적)로 비교하므로 크기가 아니라 방향만 의미가 있다.
 * 엣지에 로컬 원본이 있으면 엣지 누적이 우선이고, 이 값은 엣지 갤러리 복원용 후퇴 경로다(동기화 계약).
 */
final class Embeddings {

    private Embeddings() {
    }

    /** @return 평균 방향 (L2 노름 1). 쓸 수 있는 임베딩이 없으면 길이 0 */
    static float[] meanDirection(List<UnknownCandidate> unknowns) {
        float[] sum = null;
        for (UnknownCandidate u : unknowns) {
            float[] e = u.embedding();
            if (e == null || e.length == 0) {
                continue;
            }
            if (sum == null) {
                sum = new float[e.length];
            } else if (e.length != sum.length) {
                continue;   // 차원이 다른 벡터(다른 모델)는 섞지 않는다
            }
            double norm = norm(e);
            if (norm < 1e-6) {
                continue;
            }
            for (int i = 0; i < e.length; i++) {
                sum[i] += (float) (e[i] / norm);
            }
        }
        if (sum == null) {
            return new float[0];
        }
        double norm = norm(sum);
        if (norm < 1e-6) {
            return new float[0];   // 정반대 벡터끼리 상쇄 — 대표 방향이 없다
        }
        for (int i = 0; i < sum.length; i++) {
            sum[i] = (float) (sum[i] / norm);
        }
        return sum;
    }

    static double norm(float[] v) {
        double s = 0;
        for (float x : v) {
            s += (double) x * x;
        }
        return Math.sqrt(s);
    }
}