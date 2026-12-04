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
}
