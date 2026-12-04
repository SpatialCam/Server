package com.spatialcam.server.profile;

import java.util.List;

/**
 * Re-ID 임베딩 대표값 계산.
 *
 * <p>여러 Unknown 을 한 사람으로 묶을 때 프로필의 대표 벡터 = 각 임베딩을 단위벡터로 맞춘 뒤 더하고
 * 다시 정규화한 "평균 방향". 엣지 갤러리가 cos 유사도(단위벡터 내적)로 비교하므로 크기가 아니라 방향만 의미가 있다.
 * 엣지에 로컬 원본이 있으면 엣지 누적이 우선이고, 이 값은 엣지 갤러리 복원용 후퇴 경로다(동기화 계약).
 *
 * <p><b>전제: 엣지 Re-ID 모델은 하나</b> (모든 임베딩이 같은 차원). 차원은 처음 만난 유효 벡터가 정하고,
 * 다른 차원은 섞지 않고 건너뛴다 — 모델을 교체해 차원이 섞이는 상황이 생기면 기대 차원을 설정값으로
 * 고정하도록 바꿔야 한다(지금 규칙으로는 첫 벡터가 소수 쪽이면 다수가 버려진다).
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

    /** 엣지 Re-ID(OSNet) 차원. */
    static final int EDGE_DIM = 512;

    /**
     * 엣지가 받아 쓰는 벡터인가 — 엣지 profile_sync_apply isUnit + 차원 조건과 같다(proto ProfileUpsert "쓸 수 있는 벡터"):
     * 512-d, 모든 원소 유한, L2 norm² 0.81–1.21(= norm 0.9–1.1, 경계 제외). 동기화의 embedding·sub_embeddings 와 후보 빼기의 409
     * 판정이 이 규칙 하나를 쓴다.
     */
    static boolean usableByEdge(float[] v) {
        if (v == null || v.length != EDGE_DIM) {
            return false;
        }
        double sq = 0;
        for (float x : v) {
            if (!Float.isFinite(x)) {
                return false;
            }
            sq += (double) x * x;
        }
        return sq > 0.81 && sq < 1.21;
    }

    static double norm(float[] v) {
        double s = 0;
        for (float x : v) {
            s += (double) x * x;
        }
        return Math.sqrt(s);
    }
}