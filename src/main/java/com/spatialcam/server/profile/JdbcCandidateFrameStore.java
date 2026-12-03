package com.spatialcam.server.profile;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Optional;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class JdbcCandidateFrameStore implements CandidateFrameStore {

    /**
     * 한 문장. d = 그 후보(소유·삭제 조건을 여기서 건다 — 이후 단계는 d 가 없으면 아무것도 고르지 않는다).
     * <ul>
     *   <li>track 쪽: events_camera_time_idx 로 같은 카메라 ±창 이벤트만 보고, 참여 행(PK 앞부분 event_id)에서 같은 track 의 사람 행.
     *       그 행의 사람 id 가 비었거나 이 후보의 로컬 id 와 같을 때만 — 엣지가 재시작하면 track 번호가 1 부터 다시 붙어 창 안에서도
     *       다른 사람일 수 있고, 다른 id 가 실린 행은 엣지가 다른 사람(다른 unknown-N 이든 등록된 사람이든)으로 본 것이다.
     *       남의 장면을 보여 주느니 없는 편이 낫다(reviewer 12-03).</li>
     *   <li>local id 쪽: event_participants_person_idx(camera_id, profile_id, wall_time) 로 그 로컬 id 행만 보고, as-of 가 이 감지를
     *       가리킬 때만(LocalIdResolution 의 감지 행 고르기 규칙 그대로).</li>
     * </ul>
     * 대표 프레임은 clips.keyframe_key 가 있는 이벤트만. 소스 이벤트의 카메라 = 후보 카메라, 클립 행의 카메라 = 후보 카메라는
     * 심층 방어(event_id 는 엣지가 정하는 문자열 — 다른 카메라 기기가 같은 id 로 올린 대표 프레임이 끼지 않게).
     * 클립 연결(V17 clip_event_links, {@link com.spatialcam.server.clip.ClipLinks})은 <b>일부러 보지 않는다</b>: 연결된(합쳐진)
     * 이벤트는 자기 대표 프레임이 없고(proto 계약), 대표 이벤트의 프레임은 판정 시각이 최대 병합 허용 차(엣지 기본 1 s)만큼 달라
     * 이 이벤트의 박스로 잘라 내면 남의 장면·빈 곳이 나올 수 있다. ClipLinks 규칙으로 골라도 keyframe_key 가 null 이라 결과가 같다 —
     * 그래서 clips 를 그대로 join 한다(대표 이벤트 자신의 행은 연결과 무관하게 지금처럼 후보가 된다).
     * 가까운 순서는 이벤트 시각(wall_time) 기준이다(정렬은 wall_time — 사용자 결정, V18 주석). 엣지 a95b75a 부터 이벤트 시각은 발생
     * 추정 시각(판정 − 앞당김, 최대 3.5 s)이라 같은 사람 안에서 고르는 순서만 조금 치우칠 뿐 고를 대상은 바뀌지 않는다.
     * 돌려주는 시각은 사진 시각: 대표 프레임 = 소스 이벤트의 판정 시각, 후보 사진 = 후보 이벤트의 판정 시각(V18 judged_wall_ms,
     * null = 구 엣지 → 각각 wall_time / detected_at 으로 후퇴).
     *
     * <p><b>사진 시각 차 상한</b>(12-04 사용자 결정 (나), 기본 {@value #DEFAULT_MAX_OFFSET_MS} ms): 두 사진 시각의 차(= 응답 offsetSec)가
     * 상한을 넘는 대표 프레임은 <b>후보에서 뺀 뒤</b> 위 순서로 고른다 — 고른 뒤 검사해 통째로 404 로 만들지 않는다. 근거:
     * <ul>
     *   <li>같은 단계(pref) 안의 순서는 감지 시각과의 거리라 가장 가까운 행이 상한을 넘으면 나머지도 거의 다 넘는다. 두 방식이 갈리는 건
     *       발생 시각의 앞당김(최대 3.5 s) 때문에 거리 순서와 사진 시각 차가 조금 어긋나는 경계뿐이다. 이때도 상한 안의 행은 같은 사람의
     *       같은 순간에 가깝다.</li>
     *   <li>단계를 건너는 경우(track 행은 상한 밖, local-id 행은 상한 안): local-id 행도 as-of 규칙이 이 감지를 가리키는 같은 사람이다.
     *       화면은 "같은 사람으로 추정" 이라고 약하게 적는다. 사용자가 막으려던 것은 "다른 순간의 장면" 이지 "추정" 이 아니다.</li>
     *   <li>상한 안에 행이 하나도 없으면 없음(404)이다. 화면은 장면 칸 없이 후보 사진만 보여 준다(6d12 +75.5 s 사례).</li>
     * </ul>
     */
    private static final String FIND = """
            with d as (
                select u.event_id, u.camera_id, u.local_id, u.detected_at, e.track_id, e.judged_wall_ms as photo_ms
                from unknowns u
                join events e on e.event_id = u.event_id and e.camera_id = u.camera_id
                where u.event_id = :id
                  and u.camera_id in (select camera_id from cameras where owner_id = :owner)
                  and u.snapshot_status <> 'deleted'
                  and not exists (select 1 from profiles dp where dp.profile_id = u.profile_id and dp.deleted)
            ),
            cand as (
                select 0 as pref, pp.event_id, pp.wall_time, pp.box_x, pp.box_y, pp.box_w, pp.box_h
                from d
                join events s on s.camera_id = d.camera_id
                             and s.wall_time between d.detected_at - make_interval(secs => :window)
                                                 and d.detected_at + make_interval(secs => :window)
                join event_participants pp on pp.event_id = s.event_id
                                          and pp.track_id = d.track_id and pp.class_id = %1$d
                where pp.profile_id is null or pp.profile_id = d.local_id
                union all
                select 1, pp.event_id, pp.wall_time, pp.box_x, pp.box_y, pp.box_w, pp.box_h
                from d
                join event_participants pp on pp.camera_id = d.camera_id and pp.profile_id = d.local_id
                                          and pp.class_id = %1$d
                where (select ld.event_id from (%2$s) ld) = d.event_id
            )
            select c.pref, c.event_id, c.wall_time, c.box_x, c.box_y, c.box_w, c.box_h,
                   s.frame_width, s.frame_height, k.keyframe_key, d.detected_at,
                   s.judged_wall_ms as source_photo_ms, d.photo_ms
            from cand c
            join d on true
            join events s on s.event_id = c.event_id and s.camera_id = d.camera_id
            join clips k on k.event_id = c.event_id and k.camera_id = d.camera_id and k.keyframe_key is not null
            where abs(coalesce(s.judged_wall_ms::numeric, extract(epoch from s.wall_time) * 1000)
                      - coalesce(d.photo_ms::numeric, extract(epoch from d.detected_at) * 1000)) <= :maxOffsetMs
            order by c.pref, abs(extract(epoch from c.wall_time - d.detected_at)), c.event_id
            limit 1
            """.formatted(LocalIdResolution.PERSON_CLASS_ID,
                    LocalIdResolution.latestDetection("pp.camera_id", "pp.profile_id", "pp.wall_time"));

    /** 사진 시각 차 상한 기본값(ms). 설정: spatialcam.profile.candidate-frame-max-offset-ms. */
    static final long DEFAULT_MAX_OFFSET_MS = 10_000;

    private final JdbcClient jdbc;
    private final long maxOffsetMs;

    public JdbcCandidateFrameStore(JdbcClient jdbc,
            @Value("${spatialcam.profile.candidate-frame-max-offset-ms:" + DEFAULT_MAX_OFFSET_MS + "}") long maxOffsetMs) {
        if (maxOffsetMs < 0) {
            throw new IllegalArgumentException("spatialcam.profile.candidate-frame-max-offset-ms must be >= 0: " + maxOffsetMs);
        }
        this.jdbc = jdbc;
        this.maxOffsetMs = maxOffsetMs;
    }

    @Override
    public Optional<Frame> find(long ownerId, String unknownEventId) {
        return jdbc.sql(FIND)
                .param("id", unknownEventId)
                .param("owner", ownerId)
                .param("window", TRACK_WINDOW_SECONDS)
                .param("maxOffsetMs", maxOffsetMs)
                .query((rs, n) -> {
                    Integer x = (Integer) rs.getObject("box_x");
                    Integer y = (Integer) rs.getObject("box_y");
                    Integer w = (Integer) rs.getObject("box_w");
                    Integer h = (Integer) rs.getObject("box_h");
                    int[] box = x == null || y == null || w == null || h == null ? null : new int[] {x, y, w, h};
                    return new Frame(rs.getString("event_id"), rs.getString("keyframe_key"),
                            photoAt(rs.getObject("source_photo_ms", Long.class), rs.getObject("wall_time", OffsetDateTime.class)),
                            photoAt(rs.getObject("photo_ms", Long.class), rs.getObject("detected_at", OffsetDateTime.class)),
                            box, rs.getInt("frame_width"), rs.getInt("frame_height"),
                            rs.getInt("pref") == 0 ? Match.TRACK : Match.LOCAL_ID);
                })
                .optional();
    }

    /** 판정 시각(epoch ms)이 있으면 그것, 없으면(구 엣지) 후퇴 시각. */
    private static Instant photoAt(Long judgedMs, OffsetDateTime fallback) {
        if (judgedMs != null) {
            return Instant.ofEpochMilli(judgedMs);
        }
        return fallback == null ? null : fallback.toInstant();
    }
}
