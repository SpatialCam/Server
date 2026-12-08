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
 * (camera_id, payload-&gt;&gt;'episode_id') 로 찾는다. 목록에서 빼는 조건은 {@link #notStayFolded}(피드·안 읽음 수, hash
 * 집합)·{@link #notStayFoldedForPerson}(사람별 목록, 행마다 색인) 참고.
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

    /**
     * a(체류 이벤트 — STARTED 든 ENDED 든)와 같은 체류의 ENDED en — {@link #stayPair} 와 같은 짝 조건(같은 카메라, 같은 비어 있지 않은
     * episode_id)에서 a 쪽 단계만 묻지 않는다. a 가 ENDED 면 a 자신도 짝이다. 검색 카드가 체류의 대표로 피드와 같은 ENDED(가장 이른 것)를
     * 고를 때 쓴다.
     */
    public static String stayEndOf(String a, String en) {
        return """
                %1$s.type = 1 and %2$s
                and %1$s.camera_id = %3$s.camera_id
                and coalesce(%3$s.payload ->> 'episode_id', '') <> ''
                and %1$s.payload ->> 'episode_id' = %3$s.payload ->> 'episode_id'""".formatted(a, ended(en), en);
    }

    /**
     * 별칭 e 가 끝난 체류의 STARTED 가 아님(피드·안 읽음 수의 조건). 파라미터 :owner 가 있는 문장에서만 쓴다.
     *
     * <p>뜻은 {@code not exists (select 1 from events stay_into where stayPair(e, stay_into))} 와 같다 — STARTED·ENDED 는 같은 행일 수
     * 없어 event_id 비교가 필요 없고, ENDED 의 episode_id 가 비어 있지 않으니 e 쪽도 비어 있지 않아야 같다. 대신 "내 카메라의 끝난
     * 체류 (camera_id, episode_id)" 집합을 <b>한 번</b> 만들어 hash 로 찾는 꼴로 쓴다: 상관 not exists 는 jsonb 조건의 행 수 추정이
     * 크게 낮아(실측 76 vs 3600) planner 가 모든 ENDED 를 materialize 해 행마다 전부 비교하는 anti join 을 고를 수 있고(O(행 × ENDED),
     * 이벤트 5.5k 에서 2.1 s), 행마다 찌르도록 고정하면 추정 비용이 커져 JIT inlining 이 붙는다(12-08 VM EXPLAIN). 통계가 맞을 때
     * 상관 not exists 와 이 꼴은 거의 같고(이벤트 9.3만·ENDED 2.9만에서 안 읽음 수 143 vs 186 ms, 피드 2.2 vs 2.1 s), 이 꼴은 계획이
     * 통계에 덜 흔들린다. 대가: 요청마다 그 계정의 ENDED 전체로 집합을 만든다(2.9만 개에 약 35 ms, 선형).
     * 집합은 이 문장의 :owner 카메라로 좁힌다 — e 는 언제나 그 카메라의 행이라 결과는 같다(같은 카메라 = 계정 격리).
     */
    public static String notStayFolded(String e) {
        return """
                not (%1$s and coalesce(%2$s.payload ->> 'episode_id', '') <> ''
                     and (%2$s.camera_id, %2$s.payload ->> 'episode_id') in (
                         select stay_into.camera_id, stay_into.payload ->> 'episode_id' from events stay_into
                         where %3$s and coalesce(stay_into.payload ->> 'episode_id', '') <> ''
                           and stay_into.camera_id in (select camera_id from cameras where owner_id = :owner)))"""
                .formatted(started(e), e, ended("stay_into"));
    }

    /**
     * 사람별 목록의 체류 접기 — {@code alsoOnFoldInto} 는 접는 ENDED(별칭 stay_into)에 붙는다. ENDED 도 그 사람 목록에 있을 때만
     * STARTED 를 뺀다({@link #notFolded(String, String)} 의 S-1 과 같은 규칙 — 아니면 그 사람 목록에서 체류가 통째로 사라진다).
     *
     * <p>피드와 달리 행마다 찌른다(같은 카메라·episode 의 ENDED 를 events_loitering_episode_idx 로, {@code offset 0} 은 결과를 바꾸지
     * 않는 계획 고정): 사람 조건이 ENDED 쪽에 붙어 집합을 만들면 그 카메라의 모든 ENDED 에 사람 풀이가 돈다(검토 S1). 후보는 그 사람의
     * STARTED 몇 개뿐이라 찌르는 쪽이 싸다 — 12-08 VM EXPLAIN 첫 페이지 10 ms vs 집합 27–34 ms(이벤트 1.1만), 1.18 s vs 1.67 s(9.3만,
     * 대부분은 다른 조건의 비용).
     */
    public static String notStayFoldedForPerson(String e, String alsoOnFoldInto) {
        return "not exists (select 1 from events stay_into where %s %s offset 0)"
                .formatted(stayPair(e, "stay_into"), alsoOnFoldInto);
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
     * 체류 끝(ENDED) e 가 물려받는 arrivedVia — 같은 체류의 STARTED 들로 접힌 SETTLED 중 하나, 열 via_id·via_time.
     * {@link #stayStart} 가 고른 STARTED({@code startId}, 피드 문장에서는 {@code stay.stay_start_id})로 접힌 것을 먼저, 그 안에서
     * 판정이 가장 늦은 것: 한 episode 에 STARTED 가 여럿이면 시작 카드와 도착이 같은 STARTED 에서 온다(검토 N1). 그 STARTED 에 SETTLED 가
     * 없으면 다른 STARTED 의 것을 쓴다 — 그 SETTLED 는 접힌 STARTED 로 접혀 숨으므로 여기서마저 빠지면 피드 어디에도 없다(d017a9a 검토 n1).
     * e 가 ENDED 가 아니면 비어 있다. ENDED 는 {@link #started} 가 거짓이라 {@link #arrivedVia} 쪽이 항상 비어 있다 — 둘은 겹치지 않는다.
     *
     * <p>{@link #pair} 의 ±2분은 STARTED 쪽 열에 걸려 있어 SETTLED 를 찾을 때 색인 조건이 못 된다 — 같은 창을 SETTLED 쪽 열로 한 번
     * 더 써서(결과는 같다) events_camera_time_idx 범위 조회로 만든다(없으면 ENDED 마다 카메라의 모든 이벤트를 읽는다, 12-08 VM EXPLAIN).
     */
    static String arrivedViaStay(String e, String startId) {
        return """
                left join lateral (select v.event_id as via_id, v.wall_time as via_time
                                   from events st join events v on %1$s
                                    and v.wall_time between st.wall_time - interval '2 minutes'
                                                        and st.wall_time + interval '2 minutes'
                                   where %2$s
                                   order by (st.event_id = %3$s) desc, %4$s desc, v.event_id desc
                                   limit 1) arrived_stay on true"""
                .formatted(pair("v", "st"), stayPair("st", e), startId, judgedMs("v"));
    }

    /** e 가 접힌 STARTED 면 그것을 접은 ENDED 중 가장 이른 것(foldedInto) — 열 end_id. */
    static String stayEnd(String e) {
        return """
                left join lateral (select en.event_id as end_id from events en
                                   where %s order by en.wall_time, en.event_id limit 1) stay_end on true"""
                .formatted(stayPair(e, "en"));
    }
}
