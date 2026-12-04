package com.spatialcam.server.profile;

import java.sql.Array;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import lombok.RequiredArgsConstructor;

/**
 * Postgres 구현.
 *
 * <p><b>한 스냅숏</b>(REPEATABLE READ, 읽기 전용): 카메라 version 카운터와 프로필 행을 같은 시점으로 읽는다. 같은 카메라의 변경은
 * camera_profile_versions 행 잠금 때문에 version 순서대로만 커밋되므로(V5 주석) 스냅숏에 보이는 변경은 항상 version 의 앞부분이다
 * → "응답 version 이하의 변경은 모두 이 응답(또는 앞 페이지)에 있었다" 가 성립한다.
 *
 * <p>두 가지 모드:
 * <ul>
 *   <li><b>전체</b>(since = 0, 또는 since 가 서버 version 보다 커서 reset): 삭제되지 않은 프로필 전부 = 현재 상태. 엣지는 이 목록에서
 *       빠진 서버발 프로필을 지우므로(엣지 profile_sync_apply sweep) <b>누락 = 삭제</b> — 페이지 경계에서 행이 빠지면 안 된다.</li>
 *   <li><b>변경분</b>(0 &lt; since ≤ 서버 version): version &gt; since 인 행 전부(tombstone 포함). 한 프로필의 여러 변경은 마지막
 *       것만 남아 있다(행이 덮어씀) — 엣지 적용은 멱등이고 상태 기반이라 중간 변경이 필요 없다.</li>
 * </ul>
 * 전체 모드의 둘째 페이지부터는 엣지가 받은 version 으로 묻는다 → 변경분 모드가 이어 준다. 그 사이 바뀐 프로필은 새 version 을
 * 받으므로 둘째 페이지 이후에 나오고, 지워진 프로필은 Remove 로 나온다 — 빠지는 행이 없다.
 *
 * <p><b>다시 만들기 쌍</b>(R2 — 사용자가 합쳐진 후보를 뺌, V19 {@code rebuild_version}): 변경분 모드에서 {@code rebuild_version > since}
 * 인 살아 있는 프로필은 같은 version 으로 Remove 다음 Upsert 두 건을 낸다. 엣지 갤러리는 합칠 때 후보 벡터를 프로필 안으로 옮겨
 * 출처를 모르므로 뺀 후보의 벡터만 떼어 낼 수 없고, 같은 id 에 Upsert 만 보내면 이름만 바꾼다(엣지 profile_sync_apply 적용 순서 1)
 * → 지우고 남은 후보로 새로 만들게 한다. 엣지는 한 응답의 변경을 순서대로 적용하고, 배치 뒤 지운 id 로 인식 중이던 트랙을 다시
 * 해석한다. 전체 모드(since = 0·reset)에서는 내지 않는다: 처음 받는 엣지에는 지울 것이 없고, reset 은 서버 DB 초기화라 이 기록도
 * 함께 없다. 둘이 같은 version 이라 아래 페이지 경계 규칙이 한 페이지에 함께 싣는다(상한을 한 건 넘을 수 있다).
 *
 * <p>페이지 경계: version 은 카메라 안에서 변경마다 하나라 행끼리 겹치지 않지만, 겹치더라도 같은 version 의 행을 두 페이지로 가르지
 * 않는다(가르면 다음 페이지가 "version 초과" 로 묻기 때문에 남은 행이 영영 빠진다). 경계 version 의 행은 상한을 넘겨도 모두 싣는다.
 */
@Repository
@RequiredArgsConstructor
public class JdbcProfileSyncStore implements ProfileSyncStore {

    /**
     * merged_from(as-of 규칙, {@link LocalIdResolution#latestDetection}): 그 프로필에 묶인 적 있는 로컬 id 중 <b>지금 기준 최신 감지</b>가
     * 이 프로필인 것만. 옛 unknown-N 은 엣지 크래시 뒤 다른 사람에게 다시 붙었을 수 있다 — 그 번호를 merged_from 으로 보내면 엣지가
     * 지금 그 번호를 가진 다른 사람을 이 프로필로 흡수한다. 최신 감지가 미할당·다른 프로필이면 내지 않는다.
     * 기준 시각 = infinity(지금까지의 모든 감지). 정렬해 응답이 흔들리지 않게. 바깥 별칭은 m — latestDetection 안의 별칭 u 와
     * 겹치면 안쪽이 가려 조건이 자기 자신과 비교된다.
     */
    private static final String MERGED_FROM = """
            array(select distinct m.local_id from unknowns m
                  where m.profile_id = p.profile_id and m.camera_id = p.camera_id and m.local_id is not null
                    and (select ld.profile_id from (%s) ld) = p.profile_id
                  order by m.local_id)""".formatted(
                    LocalIdResolution.latestDetection("m.camera_id", "m.local_id", "'infinity'::timestamptz"));

    /** 대상 행(모드별 조건 %s) — 경계 version(:cutoff) 이하 전부. */
    private static final String ROWS = """
            select p.profile_id, p.version, p.deleted, p.name, p.embedding, p.rebuild_version,
                   case when p.deleted then '{}'::text[] else %s end as merged_from
            from profiles p
            where p.camera_id = :camera and p.version > :since and p.version <= :cutoff
              %%1$s
            order by p.version, p.profile_id
            """.formatted(MERGED_FROM);

    /**
     * 페이지 경계 version = 대상 행 중 :max 번째 행의 version(없으면 = 행이 :max 개 이하 → 끝까지). 이 version 이하를 <b>전부</b>
     * 싣는다 — 같은 version 의 행이 여럿이어도 두 페이지로 갈리지 않는다(클래스 설명).
     */
    private static final String CUTOFF = """
            select p.version from profiles p
            where p.camera_id = :camera and p.version > :since %1$s
            order by p.version
            offset :skip limit 1
            """;

    private static final String MORE = """
            select exists(select 1 from profiles p where p.camera_id = :camera and p.version > :cutoff %1$s)
            """;

    private final JdbcClient jdbc;

    @Override
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Page changes(String cameraId, long since, int max) {
        long current = jdbc.sql("select version from camera_profile_versions where camera_id = :camera")
                .param("camera", cameraId)
                .query(Long.class)
                .optional()
                .orElse(0L);
        boolean reset = since > current;            // 서버 DB 초기화 등 — 엣지 version 이 더 크다
        boolean full = since == 0 || reset;
        long from = full ? 0 : since;
        String filter = full ? "and not p.deleted" : "";

        long cutoff = jdbc.sql(CUTOFF.formatted(filter))
                .param("camera", cameraId)
                .param("since", from)
                .param("skip", max - 1)
                .query(Long.class)
                .optional()
                .orElse(Long.MAX_VALUE);
        List<Change> rows = new ArrayList<>();
        jdbc.sql(ROWS.formatted(filter))
                .param("camera", cameraId)
                .param("since", from)
                .param("cutoff", cutoff)
                .query(rs -> {
                    Change c = change(rs);
                    long rebuild = rs.getLong("rebuild_version");
                    if (!full && !c.deleted() && !rs.wasNull() && rebuild > since) {
                        rows.add(rebuildRemove(c));   // 다시 만들기 쌍(클래스 설명) — 같은 version, Remove 먼저
                    }
                    rows.add(c);
                });
        boolean hasMore = cutoff != Long.MAX_VALUE && jdbc.sql(MORE.formatted(filter))
                .param("camera", cameraId)
                .param("cutoff", cutoff)
                .query(Boolean.class)
                .single();

        long last = rows.isEmpty() ? from : rows.get(rows.size() - 1).version();
        long version;
        if (hasMore) {
            version = last;                          // 다음 페이지는 이 version 초과로 이어 받는다(행이 있어 반드시 전진)
        } else if (full) {
            version = Math.max(current, last);       // 현재 상태 전부를 줬다 → 그보다 큰 tombstone 은 다시 줄 필요 없다
        } else {
            version = Math.max(since, last);         // 변경이 없으면 since 그대로 (proto 계약)
        }
        return new Page(rows, version, hasMore, reset);
    }

    /** 다시 만들기 쌍의 앞쪽: 같은 프로필·같은 version 의 Remove. 엣지는 응답 순서대로 적용한다. */
    private static Change rebuildRemove(Change upsert) {
        return new Change(upsert.version(), upsert.profileId(), true, null, List.of(), new float[0]);
    }

    private static Change change(ResultSet rs) throws SQLException {
        String[] merged = (String[]) rs.getArray("merged_from").getArray();
        return new Change(
                rs.getLong("version"),
                rs.getString("profile_id"),
                rs.getBoolean("deleted"),
                rs.getString("name"),
                Arrays.asList(merged),
                readReal(rs.getArray("embedding")));
    }

    /** real[] → float[]. null 이면 길이 0 (JdbcProfileStore 와 같은 방식). */
    private static float[] readReal(Array array) throws SQLException {
        if (array == null) {
            return new float[0];
        }
        Object[] boxed = (Object[]) array.getArray();
        float[] values = new float[boxed.length];
        for (int i = 0; i < boxed.length; i++) {
            values[i] = ((Number) boxed[i]).floatValue();
        }
        return values;
    }
}
