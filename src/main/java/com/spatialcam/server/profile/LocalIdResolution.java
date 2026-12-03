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
 *   <li><b>alias, 기준 시각(as-of)</b> — 카메라 로컬 id(unknown-N)는 기준 시각 + {@value #AS_OF_TOLERANCE_SECONDS}초
 *       이전의 최신 감지 행(detected_at desc, 동시각은 event_id)이 가리키는 사람이다. 그 행이 미할당이거나 삭제된 프로필이면
 *       풀지 않는다 — 더 예전 링크로 되돌아가지 않는다. 엣지는 크래시 후 같은 번호를 새 사람에게 다시 붙인다(V3 주석).
 *       기준 시각을 두면 재사용 전 이벤트는 예전 사람으로, 재사용 후 이벤트는 새 사람으로 둘 다 맞게 풀린다.
 *       <ul>
 *         <li>이벤트·동반 대상: 기준 = 이벤트 발생 시각(wall_time). 엣지는 새 unknown-N 을 판정 프레임에서 만들고
 *             UnknownDetected 를 같은 프레임의 다른 이벤트보다 먼저 내보낸다. 그런데 감지 시각은 Re-ID 를 푼 프레임 시각
 *             그대로이고, 이벤트 발생 시각은 엣지 a95b75a 부터 판정보다 앞당겨 찍힌다(Loitering STARTED − 3.5 s, Fall − 2.0 s,
 *             Transit − 1.5 s; 엣지 EVENT_LEAD_*_SEC). 그래서 같은 프레임에서 생긴 사람도 감지가 이벤트보다 최대 3.5 s 늦게
 *             찍힌다(그 전에도 시각을 따로 찍어 ±1 ms 어긋났다) → 여유({@link #AS_OF_TOLERANCE_SECONDS})를 둔다.</li>
 *         <li>후보 제안: 기준 = 그 후보의 감지 시각. 엣지가 그때의 갤러리와 비교해 고른 id 이기 때문이다.</li>
 *       </ul>
 *       두 시각은 같은 카메라 시계에서 나온다. 한계: (1) 크래시 후 재부팅에서 NTP 동기화 전에 시계가 뒤로 가면 순서가 틀릴 수
 *       있다(엣지 NTP 는 proto 의 배포 전제). (2) 재사용 직전 여유 시간 안의 예전 사람 이벤트는 새 사람으로 풀린다 —
 *       재시작 간격이 여유보다 길다는 전제(아래 상수).</li>
 * </ol>
 * 비용: unknowns_camera_local_idx(camera_id, local_id, detected_at desc) 범위 스캔 1행 + profiles PK 조회 — 행마다
 * O(log n), 인덱스 추가 없음. 소유 범위는 호출하는 쿼리가 건다.
 */
public final class LocalIdResolution {

    /** 엣지 Re-ID 대상 클래스 = COCO person. */
    public static final int PERSON_CLASS_ID = 0;

    /**
     * as-of 경계의 여유(초): 감지가 기준 시각보다 이만큼 늦게 찍혀도 "그 이전" 으로 본다.
     * <ul>
     *   <li>왜 필요한가: 엣지는 이벤트 발생 시각을 판정 프레임보다 앞당겨 찍는다(최대 3.5 s, Loitering STARTED).
     *       같은 판정 프레임에서 unknown-N 이 생겨도 감지는 그 이벤트보다 늦게 찍히고, 여유가 없으면 그 이벤트는 등록 뒤에도
     *       영원히 이름이 없다.</li>
     *   <li><b>불변식: 여유 &gt; 엣지의 최대 앞당김(지금 3.5 s).</b> 엣지 EVENT_LEAD_*_SEC 를 늘리면 이 상수도 같이 본다
     *       (EventFeedTests.asOfCoversTheEdgeLeadOfAStartedEvent 가 3.5 s 경계를 지킨다). 지금 남는 여유는 1.5 s.</li>
     *   <li>왜 5초인가: 여유 안에서는 재사용 직전의 예전 사람 이벤트가 새 사람으로 풀릴 수 있다. 번호 재사용은 엣지가
     *       크래시 후 재시작할 때만 생기고, 재시작은 엔진(TensorRT) 로딩 때문에 5초보다 길다 [미측정 — 실측 시 갱신].
     *       그래서 5초 안에 "예전 사람의 마지막 이벤트"와 "새 사람의 첫 감지"가 같이 있을 수 없다.</li>
     * </ul>
     */
    public static final int AS_OF_TOLERANCE_SECONDS = 5;

    private LocalIdResolution() {
    }

    /**
     * {@code left join lateral (…) <alias> on true} 조각. 결과 컬럼: {@code <alias>.profile_id}, {@code <alias>.name},
     * {@code <alias>.direct}(true = 서버 id 로 직접, false = 로컬 id 를 풀었음), {@code <alias>.deleted}(direct 가
     * 삭제된 프로필 — id 는 남고 이름은 null. alias 는 삭제된 프로필로 풀지 않으므로 항상 false). 못 풀면 모두 null.
     * 삭제된 id 를 내보낼지는 호출하는 쪽이 정한다(후보 제안은 "서버 id 였다" 를 남기고, 피드 동반 대상은 숨긴다).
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
                       select r.profile_id, r.name, r.direct, r.deleted from (
                              select d.profile_id, d.name, true as direct, d.deleted, 0 as rank
                              from profiles d
                              where d.profile_id = %2$s and d.camera_id = %1$s
                              union all
                              select p.profile_id, p.name, false, false, 1
                              from (%7$s) lu
                              join profiles p on p.profile_id = lu.profile_id and p.camera_id = %1$s and not p.deleted
                       ) r
                       where %3$s = %6$d
                       order by r.rank
                       limit 1) %5$s on true
                """.formatted(camera, ref, classId, asOf, alias, PERSON_CLASS_ID, latestDetection(camera, ref, asOf));
    }

    /**
     * alias 규칙이 고르는 감지 행 하나(규칙 3 — 기준 시각 + 여유 이전의 최신, 동시각은 event_id): 결과 컬럼
     * {@code event_id}(그 UnknownDetected 이벤트), {@code profile_id}(할당 안 됐으면 null). {@link #join} 이 이 행으로 이름을
     * 풀고, 후보 제안은 이 행의 event_id 를 "제안이 가리키는 후보" 로 내보낸다 — 행을 고르는 규칙이 한 곳에만 있게.
     * 할당·삭제 여부와 무관하게 행을 고른다(이름을 풀지 않는 경우에도 "어느 감지인가" 는 정해진다).
     */
    public static String latestDetection(String camera, String ref, String asOf) {
        return """
                select u.event_id, u.profile_id from unknowns u
                where u.camera_id = %1$s and u.local_id = %2$s
                  and u.detected_at <= %3$s + interval '%4$d seconds'
                order by u.detected_at desc, u.event_id desc
                limit 1""".formatted(camera, ref, asOf, AS_OF_TOLERANCE_SECONDS);
    }

    /** 표시용 로컬 id: 사람이 아니면 엣지가 보낸 profile 을 내보내지 않는다 (위 규칙 1 과 같은 이유). */
    public static String localId(String ref, String classId) {
        return "(case when %s = %d then %s end)".formatted(classId, PERSON_CLASS_ID, ref);
    }

    /**
     * "그 사람이 이 이벤트에 나왔다" 의 참여 행 — {@code from event_participants pp … where …} 조각(별칭 pp, 풀이 결과 who).
     * 검색의 사람 조건(6-3 A)과 사람별 이벤트 목록이 같이 쓴다 — 두 화면이 같은 사람을 다르게 고르지 않게 규칙은 여기 하나.
     * 두 단계:
     * <ol>
     *   <li>좁히기(인덱스 event_participants_person_idx): 그 프로필에 연결된 적 있는 로컬 id + 서버 id 자체인 참여 행만 —
     *       없으면 내 이벤트 전체에 as-of 해석이 돈다.</li>
     *   <li>확정: as-of 규칙({@link #join})으로 풀린 프로필이 그 사람일 때만(번호 재사용 전의 다른 사람, 연결 해제 뒤 이벤트는
     *       빠진다).</li>
     * </ol>
     * 사람만(class 0 — 규칙 1). 주체·동반 구분 없음(rag_design 2절 16번). 이어 붙일 조건은 {@code and …} 로 시작한다.
     * 이름 붙은 파라미터: {@code :cameras}(카메라 id 목록 — 소유 범위, 호출자가 내 카메라로 좁혀 넘긴다), {@code :pids}(프로필 id
     * 목록). 삭제된 프로필은 as-of 가 풀지 않으므로(위 3) 자연히 아무것도 고르지 않는다.
     */
    public static String personRows() {
        return PERSON_ROWS;
    }

    private static final String PERSON_ROWS = """
            from event_participants pp
            %s
            where pp.camera_id in (:cameras)
              and pp.class_id = %d
              and pp.profile_id in (select u.local_id from unknowns u
                                    where u.profile_id in (:pids) and u.camera_id in (:cameras)
                                    union all
                                    select p.profile_id from profiles p where p.profile_id in (:pids))
              and who.profile_id in (:pids)
            """.formatted(join("who", "pp.camera_id", "pp.profile_id", "pp.class_id", "pp.wall_time"), PERSON_CLASS_ID);
}
