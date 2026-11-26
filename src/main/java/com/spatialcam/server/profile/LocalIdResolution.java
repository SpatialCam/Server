package com.spatialcam.server.profile;

/**
 * 엣지가 보낸 사람 id(EventDTO / SceneObject 의 profile_id, 후보의 best_profile_id) → 등록 프로필. <b>규칙은 여기 하나</b>:
 * 이벤트 피드(주체·동반 대상), 후보 제안, 그리고 나중에 RAG 렌더러가 이 SQL 조각을 같이 쓴다.
 *
 * <ol>
 *   <li><b>사람만</b> — 대상 클래스가 COCO person(0)이 아니면 풀지 않는다. 엣지 Re-ID(OSNet)는 사람 모델이라 다른 클래스의
 *       profile 은 의미가 없다(구 엣지에서 주체 클래스가 흔들려 개 이벤트에 사람 id 가 실린 사례). 저장은 받은 그대로 두고
 *       읽을 때만 무시한다 — 빠진 이름이 잘못된 이름보다 낫다.</li>
 *   <li><b>direct</b> — 그 카메라의 서버 프로필 id (5단계 동기화 이후 엣지가 서버 id 로 보낼 때). 삭제된 프로필이면 id 는 남고
 *       이름은 없다(tombstone 은 name 이 이미 null).</li>
 *   <li><b>alias, 기준 시각(as-of)</b> — 카메라 로컬 id(unknown-N)는 기준 시각 <b>이전</b>(같은 시각 포함)의 최신 감지 행
 *       (detected_at desc, 동시각은 event_id)이 가리키는 사람이다. 그 행이 미할당이거나 삭제된 프로필이면 풀지 않는다 —
 *       더 예전 링크로 되돌아가지 않는다. 엣지는 크래시 후 같은 번호를 새 사람에게 다시 붙인다(V3 주석). 기준 시각을
 *       두면 재사용 전 이벤트는 예전 사람으로, 재사용 후 이벤트는 새 사람으로 둘 다 맞게 풀린다.
 *       <ul>
 *         <li>이벤트·동반 대상: 기준 = 이벤트 발생 시각(wall_time). 엣지는 새 unknown-N 을 판정 프레임에서 만들고
 *             UnknownDetected 를 같은 프레임의 다른 이벤트보다 먼저 내보내므로, 그 번호를 쓰는 이벤트는 항상 그 감지 이후다.</li>
 *         <li>후보 제안: 기준 = 그 후보의 감지 시각. 엣지가 그때의 갤러리와 비교해 고른 id 이기 때문이다.</li>
 *       </ul>
 *       두 시각은 같은 카메라 시계에서 나온다. 한계: 크래시 후 재부팅에서 NTP 동기화 전에 시계가 뒤로 가면 순서가 틀릴 수
 *       있다(엣지 NTP 는 proto 의 배포 전제).</li>
 * </ol>
 * 비용: unknowns_camera_local_idx(camera_id, local_id, detected_at desc) 범위 스캔 1행 + profiles PK 조회 — 행마다
 * O(log n), 인덱스 추가 없음. 소유 범위는 호출하는 쿼리가 건다.
 */
public final class LocalIdResolution {

    /** 엣지 Re-ID 대상 클래스 = COCO person. */
    public static final int PERSON_CLASS_ID = 0;

    private LocalIdResolution() {
    }

    /**
     * {@code left join lateral (…) <alias> on true} 조각. 결과 컬럼: {@code <alias>.profile_id}, {@code <alias>.name},
     * {@code <alias>.direct}(true = 서버 id 로 직접, false = 로컬 id 를 풀었음). 못 풀면 셋 다 null.
     * 인자는 SQL 식이다 (사용자 입력이 아니라 호출 코드의 컬럼 이름).
     *
     * @param alias   결과 별칭
     * @param camera  카메라 id 식
     * @param ref     엣지가 보낸 id 식 (null 이면 못 풂)
     * @param classId 대상 클래스 식
     * @param asOf    기준 시각 식 (timestamptz)
     */
    public static String join(String alias, String camera, String ref, String classId, String asOf) {
        return """
                left join lateral (
                       select r.profile_id, r.name, r.direct from (
                              select d.profile_id, d.name, true as direct, 0 as rank
                              from profiles d
                              where d.profile_id = %2$s and d.camera_id = %1$s
                              union all
                              select p.profile_id, p.name, false, 1
                              from (select u.profile_id from unknowns u
                                    where u.camera_id = %1$s and u.local_id = %2$s and u.detected_at <= %4$s
                                    order by u.detected_at desc, u.event_id desc
                                    limit 1) lu
                              join profiles p on p.profile_id = lu.profile_id and p.camera_id = %1$s and not p.deleted
                       ) r
                       where %3$s = %6$d
                       order by r.rank
                       limit 1) %5$s on true
                """.formatted(camera, ref, classId, asOf, alias, PERSON_CLASS_ID);
    }

    /** 표시용 로컬 id: 사람이 아니면 엣지가 보낸 profile 을 내보내지 않는다 (위 규칙 1 과 같은 이유). */
    public static String localId(String ref, String classId) {
        return "(case when %s = %d then %s end)".formatted(classId, PERSON_CLASS_ID, ref);
    }
}
