package com.spatialcam.server.profile;

import java.util.List;

/**
 * 서버 → 엣지 프로필 동기화(GetProfileChanges)의 읽기 포트. 계약은 proto edge_event.proto "프로필 동기화" 절.
 */
public interface ProfileSyncStore {

    /**
     * 한 카메라의 since 이후 변경 한 페이지. 한 스냅숏(같은 트랜잭션) 안에서 카메라 version 과 프로필 행을 읽는다.
     *
     * @param cameraId 인증된 기기의 카메라
     * @param since    엣지가 마지막으로 적용한 version (0 = 처음, 전체 요청)
     * @param max      페이지 상한 (1 이상)
     */
    Page changes(String cameraId, long since, int max);

    /**
     * @param changes version 오름차순
     * @param version 엣지가 이 페이지를 적용한 뒤 저장할 version
     * @param hasMore 이어 받을 페이지가 있다
     * @param reset   since 기준 변경분을 줄 수 없어 전체 현재 상태(삭제 제외)를 준다 — 첫 페이지에만
     */
    record Page(List<Change> changes, long version, boolean hasMore, boolean reset) {
    }

    /**
     * 프로필 1개의 현재 상태. deleted 면 tombstone(Remove) — 이름·임베딩·mergedFrom 은 비어 있다.
     *
     * @param mergedFrom 이 프로필로 풀리는 엣지 로컬 id — 그 로컬 id 의 <b>최신</b> 감지가 이 프로필에 묶인 것만
     * @param embedding  저장된 대표 임베딩(검증 전, 없으면 길이 0)
     * @param subEmbeddings 하위 대표 벡터 = 지금 묶인 후보의 임베딩, 엣지가 쓸 수 있는 것만 최근 감지부터 최대 8개(proto
     *                   ProfileUpsert.sub_embeddings). Remove 면 빈 목록
     * @param rebuildVersion proto rebuild_version: Upsert = 그 프로필의 profiles.rebuild_version(다시 만든 적 없으면 0),
     *                   다시 만들기 쌍의 Remove = 같은 값(> 0), 진짜 삭제(tombstone) = 항상 0
     */
    record Change(long version, String profileId, boolean deleted, String name, List<String> mergedFrom,
                  float[] embedding, List<float[]> subEmbeddings, long rebuildVersion) {
    }
}
