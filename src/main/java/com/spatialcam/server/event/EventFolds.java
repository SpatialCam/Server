package com.spatialcam.server.event;

/**
 * 같은 도착의 카드 접기(사용자 결정 12-04): 이동이 멈춤으로 끝난 Transit(SETTLED)과 곧바로 이어진 체류 시작 Loitering(STARTED)은
 * 같은 도착을 두 번 말한다 — 피드·사람별 목록·안 읽음 수·검색에서 STARTED 카드 하나로 보인다. 이벤트·색인·클립은 그대로이고
 * 읽을 때 계산한다(마이그레이션 없음).
 *
 * <p>쌍 조건(SETTLED s, STARTED f):
 * <ul>
 *   <li>같은 카메라, 같은 엣지 프로세스(event_id "&lt;camera_id&gt;-&lt;start_ms&gt;-&lt;seq&gt;" 에서 마지막 "-seq" 앞), 같은 track_id —
 *       track 은 프로세스마다 다시 센다. 형식이 다른 id 는 접두어가 자기 자신이라 접히지 않는다(보수적).</li>
 *   <li>f 의 판정 시각이 s 의 판정 시각 이후 {@value #WINDOW_MS} ms 안(판정 시각이 없는 구 엣지는 발생 시각).</li>
 *   <li>프로필은 보지 않는다 — 실측 3쌍 중 2쌍은 SETTLED 쪽이 아직 unknown 이다.</li>
 *   <li>STARTED = 렌더러와 같은 해석(ENDED 가 아니면 STARTED, 문자열·숫자 저장 모두). SETTLED = end 가 SETTLED(문자열·숫자).</li>
 * </ul>
 * 발생 시각 ±2분 조건은 결과를 바꾸지 않고 events_camera_time_idx 로 짝 후보를 좁힌다.
 *
 * <p><b>체류 카드 접기(사용자 결정 12-07)</b>: 한 체류의 시작(Loitering STARTED)과 끝(ENDED)은 같은 체류를 두 번 말한다 — ENDED 가
 * 오면 피드·사람별 목록·안 읽음 수에서 STARTED 가 빠지고 ENDED 카드 하나로 보인다. 이것도 읽을 때 계산한다(마이그레이션 없음).
 * 쌍 조건(STARTED st, ENDED en)은 <b>같은 카메라의 같은 비어 있지 않은 episode_id</b> 뿐이다 — track·프로필·프로세스·시간 창은 보지
 * 않는다(가림 뒤 handover 로 track·사람이 바뀌어도 엣지가 같은 episode 로 묶은 것이 한 체류이고, 체류 길이에는 상한이 없다).
 * episode_id 가 없거나 빈 이벤트(구 엣지)는 짝짓지 않는다. 같은 카메라 조건이 곧 계정 격리다(카메라의 주인은 하나).
 * 한 행에서 짝을 찾는 lateral 은 두 쪽 모두 {@code type = 1} 이라 partial index events_loitering_episode_idx
 * (camera_id, payload-&gt;&gt;'episode_id') 로 찾는다. 목록에서 빼는 조건은 {@link #notStayFolded} 참고(hash 집합).
 * SETTLED 는 그대로 STARTED 로 접히고, ENDED 가 그 STARTED 의 arrivedVia 를 물려받는다.
 */
public final class EventFolds {

    /** STARTED 가 SETTLED 판정 뒤 이 안에 판정되면 같은 도착(실측: 2.00 s 3쌍, 다음으로 가까운 쌍 4.3 s). */
    public static final long WINDOW_MS = 2500;

    private EventFolds() {
    }

    static String settled(String a) {
        return "(%1$s.type = 3 and %1$s.payload ->> 'end' in ('TRANSIT_END_SETTLED', '1'))".formatted(a);
    }

    static String started(String a) {
        return "(%1$s.type = 1 and coalesce(%1$s.payload ->> 'phase', '') not in ('LOITERING_PHASE_ENDED', '2'))"
                .formatted(a);
    }

    /** {@link #started} 의 반대 — 렌더러(JdbcRenderInputStore.phase)와 같은 해석: 이름 또는 숫자 저장('2'). */
    static String ended(String a) {
        return "(%1$s.type = 1 and %1$s.payload ->> 'phase' in ('LOITERING_PHASE_ENDED', '2'))".formatted(a);
    }

    private static String process(String a) {
        return "regexp_replace(%s.event_id, '-[0-9]+$', '')".formatted(a);
    }

    /** s(SETTLED) 가 f(STARTED) 로 접히는 조건 — 두 별칭 모두 events. */
    public static String pair(String s, String f) {
        return """
                %1$s and %2$s
                and %4$s.camera_id = %3$s.camera_id and %4$s.track_id = %3$s.track_id and %4$s.event_id <> %3$s.event_id
                and %4$s.wall_time between %3$s.wall_time - interval '2 minutes' and %3$s.wall_time + interval '2 minutes'
                and %5$s = %6$s
                and %7$s between %8$s and %8$s + %9$d""".formatted(settled(s), started(f), s, f,
                process(f), process(s), judgedMs(f), judgedMs(s), WINDOW_MS);
    }

    /** 별칭 e 가 접힌 SETTLED 가 아님(피드·사람별·안 읽음 수의 조건). */
    public static String notFolded(String e) {
        return notFolded(e, "");
    }

    /**
     * 조건을 더 건 접기 — {@code alsoOnFoldInto} 는 접는 쪽(별칭 fold_into)에 붙는다. 사람별 목록은 접는 STARTED 도 그 목록에 있을
     * 때만 접는다(검토 S-1: 재식별 차이로 STARTED 가 다른 사람이면 그 사람 목록에서 둘 다 사라지던 구멍).
     */
    public static String notFolded(String e, String alsoOnFoldInto) {
        return "not exists (select 1 from events fold_into where %s %s)".formatted(pair(e, "fold_into"), alsoOnFoldInto);
    }

    /** 판정 시각(없으면 발생 시각), epoch ms — 정렬·창 비교에 같은 식을 쓴다. */
    public static String judgedMs(String a) {
        return "coalesce(%1$s.judged_wall_ms, (extract(epoch from %1$s.wall_time) * 1000)::bigint)".formatted(a);
    }

    /** e 가 STARTED 면 그리로 접힌 SETTLED 중 판정이 가장 늦은 것(arrivedVia) — lateral 하위 질의, 열 via_id·via_time. */
    static String arrivedVia(String e) {
        return """
                left join lateral (select via.event_id as via_id, via.wall_time as via_time from events via
                                   where %s order by %s desc, via.event_id desc limit 1) arrived on true"""
                .formatted(pair("via", e), judgedMs("via"));
    }

    /** e 가 접힌 SETTLED 면 그것을 접은 STARTED 중 판정이 가장 이른 것(foldedInto) — 열 into_id. */
    static String foldedInto(String e) {
        return """
                left join lateral (select into_ev.event_id as into_id from events into_ev
                                   where %s order by %s, into_ev.event_id limit 1) folded on true"""
                .formatted(pair(e, "into_ev"), judgedMs("into_ev"));
    }

    /**
     * st(STARTED) 가 en(ENDED) 로 접히는 조건 — 두 별칭 모두 events. episode_id 로만 짝짓는다(빈 값끼리는 절대 짝짓지 않는다).
     * 식 {@code payload ->> 'episode_id'} 는 events_loitering_episode_idx 의 식과 글자 그대로 같아야 한다.
     */
    public static String stayPair(String st, String en) {
        return """
                %1$s and %2$s
                and %3$s.camera_id = %4$s.camera_id
                and coalesce(%4$s.payload ->> 'episode_id', '') <> ''
                and %3$s.payload ->> 'episode_id' = %4$s.payload ->> 'episode_id'
                and %3$s.event_id <> %4$s.event_id""".formatted(started(st), ended(en), st, en);
    }

    /** 별칭 e 가 끝난 체류의 STARTED 가 아님(피드·안 읽음 수의 조건). 파라미터 :owner 가 있는 문장에서만 쓴다. */
    public static String notStayFolded(String e) {
        return notStayFolded(e, "");
    }

    /**
     * 조건을 더 건 체류 접기 — {@code alsoOnFoldInto} 는 접는 ENDED(별칭 stay_into)에 붙는다. 사람별 목록은 ENDED 도 그 사람 목록에
     * 있을 때만 STARTED 를 뺀다({@link #notFolded(String, String)} 의 S-1 과 같은 규칙 — 아니면 그 사람 목록에서 체류가 통째로 사라진다).
     *
     * <p>뜻은 {@code not exists (select 1 from events stay_into where stayPair(e, stay_into))} 와 같다 — STARTED·ENDED 는 같은 행일 수
     * 없어 event_id 비교가 필요 없고, ENDED 의 episode_id 가 비어 있지 않으니 e 쪽도 비어 있지 않아야 같다. 대신 "내 카메라의 끝난
     * 체류 (camera_id, episode_id)" 집합을 <b>한 번</b> 만들어 hash 로 찾는 꼴로 쓴다: not exists 로 쓰면 jsonb 조건의 행 수 추정이
     * 크게 낮아(실측 76 vs 3600) planner 가 모든 ENDED 를 materialize 해 행마다 전부 비교하는 anti join 을 고르거나(O(행 × ENDED),
     * 이벤트 5.5k 에서 2.1 s), 행마다 찌르는 하위 계획의 추정 비용이 커져 JIT inlining 으로 2 s 를 쓴다(12-08 VM EXPLAIN).
     * 집합은 이 문장의 :owner 카메라로 좁힌다 — e 는 언제나 그 카메라의 행이라 결과는 같다(같은 카메라 = 계정 격리).
     */
    public static String notStayFolded(String e, String alsoOnFoldInto) {
        return """
                not (%1$s and coalesce(%2$s.payload ->> 'episode_id', '') <> ''
                     and (%2$s.camera_id, %2$s.payload ->> 'episode_id') in (
                         select stay_into.camera_id, stay_into.payload ->> 'episode_id' from events stay_into
                         where %3$s and coalesce(stay_into.payload ->> 'episode_id', '') <> ''
                           and stay_into.camera_id in (select camera_id from cameras where owner_id = :owner)
                           %4$s))""".formatted(started(e), e, ended("stay_into"), alsoOnFoldInto);
    }

    /**
     * e 가 ENDED 면 같은 체류의 STARTED 중 가장 이른 것(stayStart) — lateral 하위 질의, 열 stay_start_id·stay_start_time
     * (피드 문장에 클립의 start_time 열이 이미 있어 이름을 겹치지 않게 한다).
     */
    static String stayStart(String e) {
        return """
                left join lateral (select st.event_id as stay_start_id, st.wall_time as stay_start_time from events st
                                   where %s order by st.wall_time, st.event_id limit 1) stay on true"""
                .formatted(stayPair("st", e));
    }

    /**
     * e 가 ENDED 면 그 체류의 STARTED 로 접힌 SETTLED 중 판정이 가장 늦은 것(물려받는 arrivedVia) — 열 via_id·via_time.
     * ENDED 는 {@link #started} 가 거짓이라 {@link #arrivedVia} 쪽이 항상 비어 있다 — 둘은 겹치지 않는다.
     *
     * <p>STARTED 마다 SETTLED 를 안쪽 lateral(limit 1)로 찾는다 — 평범한 join 이면 planner 가 카메라의 모든 SETTLED 를 읽어 hash join
     * 하고(12-08 VM EXPLAIN: ENDED 한 행에 1 ms, 카메라 이벤트 수에 비례), {@link #pair} 의 ±2분은 STARTED 쪽 열에 걸려 있어 SETTLED 를
     * 찾을 때 색인 조건이 못 된다. 그래서 같은 창을 SETTLED 쪽 열로 한 번 더 써서(결과는 같다) events_camera_time_idx 범위 조회로 만든다.
     * 결과는 "모든 (STARTED, SETTLED) 쌍 중 판정이 가장 늦은 SETTLED" 와 같다(각 STARTED 의 최댓값 중 최댓값, 같은 순서 키).
     */
    static String arrivedViaStay(String e) {
        return """
                left join lateral (select via.via_id, via.via_time from events st
                                   cross join lateral (select v.event_id as via_id, v.wall_time as via_time, %3$s as via_judged
                                                       from events v
                                                       where %1$s
                                                         and v.wall_time between st.wall_time - interval '2 minutes'
                                                                             and st.wall_time + interval '2 minutes'
                                                       order by %3$s desc, v.event_id desc limit 1) via
                                   where %2$s
                                   order by via.via_judged desc, via.via_id desc limit 1) arrived_stay on true"""
                .formatted(pair("v", "st"), stayPair("st", e), judgedMs("v"));
    }

    /** e 가 접힌 STARTED 면 그것을 접은 ENDED 중 가장 이른 것(foldedInto) — 열 end_id. */
    static String stayEnd(String e) {
        return """
                left join lateral (select en.event_id as end_id from events en
                                   where %s order by en.wall_time, en.event_id limit 1) stay_end on true"""
                .formatted(stayPair(e, "en"));
    }
}
