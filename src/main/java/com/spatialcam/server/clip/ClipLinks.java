package com.spatialcam.server.clip;

/**
 * "이 이벤트의 클립" 을 고르는 SQL 조각 — 클립 1개 ↔ 이벤트 N개(V17 clip_event_links, ClipHeader.extra_event_ids).
 *
 * <p>규칙(조회하는 모든 곳이 같게):
 * <ol>
 *   <li>그 이벤트 자신이 대표인 클립(clips.event_id = 이벤트)이 있으면 그것. 병합을 끈 엣지·병합 전 클립과 같은 동작.
 *       클립 행의 카메라 = 이벤트의 카메라일 때만 — event_id 는 엣지가 정하는 문자열이라 다른 카메라 기기가 같은 id 로 올린 클립이
 *       남의 이벤트에 붙지 않게(사용자 격리, 12-03). 쓰기 쪽도 막지만({@link ClipIngest}) 읽기에서도 한 번 더 건다.</li>
 *   <li>없으면 그 이벤트를 연결한 클립 — 연결 행의 카메라 = 이벤트의 카메라일 때만(V17 주석, 심층 방어). 여러 클립이 연결했으면
 *       가장 최근에 (재)수신된 것, 같으면 대표 event_id 순(결과가 흔들리지 않게).</li>
 * </ol>
 * 연결로 고른 클립에서:
 * <ul>
 *   <li>{@code event_time} = 그 이벤트 자신의 발생 시각 → 재생 위치 = 이벤트 wall_time − 클립 start_time (proto 계약).
 *       clips.event_time 은 대표 이벤트의 것이다.</li>
 *   <li>{@code keyframe_key} = null — 대표 프레임은 대표 이벤트의 판정 프레임이라 이 이벤트의 박스·시각과 맞지 않는다
 *       ("extra 이벤트는 자기 썸네일이 없다", proto 계약). 이미지 인덱싱은 그래서 keyframe-absent 로 기록된다.</li>
 *   <li>{@code updated_at} = 클립 행의 판 그대로 — 재전송으로 클립이 바뀌면 연결된 이벤트의 이미지 할 일도 다시 나온다.</li>
 * </ul>
 * 이벤트가 클립보다 늦게 와도(메타 지연) 조회 시점의 join 이라 순서와 무관하게 연결된다.
 *
 * <p>모양: {@code left join lateral (…) <alias> on true} — 이벤트 1행당 최대 1행이라 바깥 행이 늘지 않는다.
 * 나오는 칼럼: event_id(클립의 대표 event_id — 클립 유무 판정용), object_key, content_type, start_time, end_time, event_time,
 * keyframe_key, updated_at, linked(연결로 골랐으면 true).
 */
public final class ClipLinks {

    private ClipLinks() {
    }

    /**
     * @param alias      결과 별칭 (예: "c")
     * @param eventId    이벤트 id 식 (예: "e.event_id")
     * @param cameraId   이벤트 카메라 식 (예: "e.camera_id") — 연결 행의 카메라와 맞춘다
     * @param wallTime   이벤트 발생 시각 식 (예: "e.wall_time") — 연결로 고른 클립의 event_time
     */
    public static String leftJoin(String alias, String eventId, String cameraId, String wallTime) {
        return """
                left join lateral (
                    select own.event_id, own.object_key, own.content_type, own.start_time, own.end_time,
                           own.event_time, own.keyframe_key, own.updated_at, false as linked
                    from clips own
                    where own.event_id = %2$s and own.camera_id = %3$s
                    union all
                    (select lk.event_id, lk.object_key, lk.content_type, lk.start_time, lk.end_time,
                            %4$s, null::text, lk.updated_at, true
                     from clip_event_links l
                     join clips lk on lk.event_id = l.clip_event_id and lk.camera_id = l.camera_id
                     where l.event_id = %2$s and l.camera_id = %3$s
                     order by lk.updated_at desc, lk.event_id
                     limit 1)
                    order by linked
                    limit 1
                ) %1$s on true""".formatted(alias, eventId, cameraId, wallTime);
    }
}
