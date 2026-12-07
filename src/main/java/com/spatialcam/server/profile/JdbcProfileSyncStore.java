package com.spatialcam.server.profile;

import java.sql.Array;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.springframework.beans.factory.annotation.Value;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;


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
 * <p><b>다시 만들기 쌍</b>(R2 — 사용자가 합쳐진 후보를 뺌, V19 {@code rebuild_version}): {@code rebuild_version > since}(전체 모드는
 * since = 0)인 살아 있는 프로필은 같은 version(지금 version)으로 Remove 다음 Upsert 두 건을 낸다. 엣지 갤러리는 합칠 때 후보 벡터를
 * 프로필 안으로 옮겨 출처를 모르므로 뺀 후보의 벡터만 떼어 낼 수 없고, 이미 있는 id 에 Upsert 만 보내면 이름 갱신 + 로컬 흡수만 한다
 * (proto ProfileUpsert 적용 A) → 지우고 남은 후보로 새로 만들게 한다(적용 B). 엣지는 한 응답을 순서대로 적용하고, 배치 뒤 지운 id 로
 * 인식 중이던 트랙을 다시 해석한다. 전체 모드(since = 0·reset)에도 낸다(사용자 결정 12-04): 엣지는 서버 DB 초기화가 아니어도
 * (version 역행 감지·재동기화 요청·재설치) since = 0 으로 묻는데, 그때 쌍이 없으면 뺀 후보의 벡터가 엣지에 남는다. p 가 없는 엣지는
 * Remove 를 무시한다. 둘이 같은 version 이라 아래 페이지 경계 규칙이 한 페이지에 함께 싣는다(상한을 넘을 수 있다).
 * proto 8fd06d1 부터 이 쌍은 <b>옛 엣지용</b>이다: 모든 Upsert 에 rebuild_version 을 싣고(없으면 0) 새 엣지는 저장값과 다르면
 * 다시 만든다 — 쌍의 Remove 에는 rebuild_version(&gt; 0)을 실어 표시하고 새 엣지는 그것을 무시한다. 진짜 삭제의 Remove 는 항상 0.
 * 옛 엣지의 한계: 전체 동기화가 여러 페이지로 나뉘면 2페이지부터는 변경분 모드라(since = 앞 페이지 version) rebuild_version 이 그
 * 경계 이하인 프로필은 쌍 없이 와서 다시 만들지 못한다. 새 엣지는 Upsert 비교로 풀리므로 서버는 고치지 않는다.
 * 불변식: rebuild_version &gt; 0 인 프로필의 Upsert 는 쌍이 아니어도 쓸 수 있는 embedding 을 싣는다 — <b>쓰기 경로가 보장한다</b>:
 * detach 는 그런 평균을 만들 수 없으면 거부하고(409), attach 는 새 평균이 못 쓰는 값이면 저장된 대표를 유지한다
 * ({@link ProfileService#attach}). 그래도 깨진 행(옛 데이터·직접 수정)이 있으면 여기서는 Remove 를 붙이지 않고 Upsert 만 보낸다 —
 * 엣지는 서버 벡터가 없는 Upsert 를 다시 만들지 않고 적용 A 로 후퇴한다(사람을 잃지 않음, WARN).
 *
 * <p><b>로컬 unknown 을 잊게 하기</b>(V24 unknown_removals, 사용자 결정 12-07): 이름 없는 후보의 감지 이벤트를 지우면 그 로컬 id 의
 * {@code ProfileRemove(profile_id = "unknown-N", rebuild_version = 0)} 을 그 기록의 version 자리에 낸다 — 엣지의 Remove 처리는
 * id 의 출처를 가리지 않고 갤러리에서 지운다. 모든 모드(변경분·since = 0·reset)에 싣는다. 그 로컬 id 에 더 나중 감지가 있으면
 * (번호가 다른 사람에게 다시 쓰임) 내지 않고, 엣지 로컬 unknown 형식("unknown-…")이 아닌 id 도 내지 않는다(등록된 사람의 id 를
 * Remove 하지 않게). 페이지 경계는 프로필 행과 이 기록을 합친 version 순서로 센다.
 *
 * <p><b>하위 대표 벡터</b>(proto ProfileUpsert.sub_embeddings, 사용자 결정 12-04): 이 프로필에 지금 묶인 후보 하나에 하나, 감지 시각
 * (= wall_time) 최근부터(같으면 event_id 내림차순), 엣지가 쓸 수 없는 벡터({@link Embeddings#usableByEdge})는 건너뛰고 앞에서 8개.
 * 엣지는 프로필을 새로 만들 때(적용 B)만 쓴다.
 *
 * <p><b>응답 크기</b>: 행 수 상한(max)과 별도로 약 {@code spatialcam.profile.sync-page-bytes}(기본 3 MB, 엣지 수신 상한 8 MB 보다 작게)
 * 에서 자른다. 자를 때도 같은 version 은 가르지 않고, 첫 version 묶음은 예산을 넘어도 싣는다(페이지가 반드시 전진).
 * 다시 만들기 쌍은 행 하나가 변경 둘이 되므로 한 페이지의 changes 는 최대 2 × max 개까지 될 수 있다(엣지는 개수를 검증하지 않음).
 * tombstone 은 정리하지 않는다(삭제 기록은 영구 — 정리하면 오래 꺼져 있던 엣지가 삭제를 못 받는다).
 *
 * <p>페이지 경계: version 은 카메라 안에서 변경마다 하나라 행끼리 겹치지 않지만, 겹치더라도 같은 version 의 행을 두 페이지로 가르지
 * 않는다(가르면 다음 페이지가 "version 초과" 로 묻기 때문에 남은 행이 영영 빠진다). 경계 version 의 행은 상한을 넘겨도 모두 싣는다.
 */
@Slf4j
@Repository
public class JdbcProfileSyncStore implements ProfileSyncStore {

    /** 하위 대표 벡터 상한 = 엣지 갤러리 max_subs. */
    static final int MAX_SUBS = 8;

    /**
     * 하위 대표 후보로 읽는 행 상한(프로필마다) — 못 쓰는 벡터를 건너뛰고도 8개를 채울 만큼. 한계: 최근 32개 중 쓸 수 있는 것이
     * 8개 미만이면 더 오래된 쓸 수 있는 후보가 있어도 8개를 못 채운다(엣지는 정규화된 벡터만 보내므로 실제로는 거의 없음).
     */
    private static final int SUB_SCAN = 32;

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
            select v from (
                select p.version as v from profiles p
                where p.camera_id = :camera and p.version > :since %1$s
                %2$s) x
            order by v
            offset :skip limit 1
            """;
    private static final String MORE = """
            select exists(select 1 from profiles p where p.camera_id = :camera and p.version > :cutoff %1$s)
                or exists(select 1 from unknown_removals r
                          where r.camera_id = :camera and r.version > :cutoff and %2$s)
            """;
    /**
     * 잊을 로컬 unknown(V24 unknown_removals — 이름 없는 후보의 감지 이벤트를 지움) 중 지금도 유효한 것: 엣지 로컬 unknown 형식이고
     * (쓸 때도 거르지만 여기서 한 번 더 — 등록된 사람의 id "p-…" 를 Remove 로 내지 않게), 그 로컬 id 에 지운 감지보다 나중 감지가
     * 없다. 엣지는 크래시 뒤 같은 번호를 다른 사람에게 다시 붙이므로, 나중 감지가 있으면 그 번호는 이미 다른 사람이다 — 내보내면
     * 엣지가 그 사람의 unknown 을 지운다. 순서는 이름 풀이(as-of)와 같다: 감지 시각, 같으면 event_id.
     */
    private static final String REMOVAL_VALID = """
            r.local_id like 'unknown-%' and not exists (select 1 from unknowns n
                        where n.camera_id = r.camera_id and n.local_id = r.local_id
                          and (n.detected_at, n.event_id) > (r.detected_at, r.event_id))""";
    private static final String REMOVAL_VERSIONS = """
            union all
            select r.version from unknown_removals r
            where r.camera_id = :camera and r.version > :since and %s""".formatted(REMOVAL_VALID);
    private static final String REMOVALS = """
            select r.version, r.local_id from unknown_removals r
            where r.camera_id = :camera and r.version > :since and r.version <= :cutoff and %s
            order by r.version""".formatted(REMOVAL_VALID);

    /** 하위 대표 벡터: 프로필마다 최근 감지부터 SUB_SCAN 개까지(임베딩이 있는 것만) — 쓸 수 있는지는 Java 에서 고른다. */
    private static final String SUBS = """
            select profile_id, embedding from (
                   select u.profile_id, u.embedding,
                          row_number() over (partition by u.profile_id order by u.detected_at desc, u.event_id desc) as n
                   from unknowns u
                   where u.profile_id in (:ids) and u.embedding is not null and u.snapshot_status <> 'deleted') s
            where s.n <= :scan
            order by s.profile_id, s.n
            """;

    private final JdbcClient jdbc;
    private final long pageBytes;

    public JdbcProfileSyncStore(JdbcClient jdbc,
                                @Value("${spatialcam.profile.sync-page-bytes:3000000}") long pageBytes) {
        this.jdbc = jdbc;
        this.pageBytes = pageBytes;
    }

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

        // 잊을 로컬 unknown 은 모든 모드에 싣는다(검토 12-08). 전체 모드(since = 0·reset)에서 빼면 한 페이지 응답의 version 이
        // max(current, last) 라 기록을 영영 지나가고, 여러 페이지면 2페이지(변경분 모드)부터 실려 페이지 수에 따라 결과가 갈린다.
        // 섞어도 안전하다: 엣지는 since = 0 과 reset 을 같은 "전체" 로 처리하고, 목록에서 빠진 것을 지우는 정리는 서버발 프로필 id 만
        // 대상으로 한다 — 로컬 unknown 의 Remove 는 일반 삭제로 적용된다(없으면 무시).
        long cutoff = jdbc.sql(CUTOFF.formatted(filter, REMOVAL_VERSIONS))
                .param("camera", cameraId)
                .param("since", from)
                .param("skip", max - 1)
                .query(Long.class)
                .optional()
                .orElse(Long.MAX_VALUE);
        List<Row> found = jdbc.sql(ROWS.formatted(filter))
                .param("camera", cameraId)
                .param("since", from)
                .param("cutoff", cutoff)
                .query((rs, n) -> row(rs))
                .list();
        Map<String, List<float[]>> subs = subEmbeddings(found.stream()
                .filter(r -> !r.deleted()).map(Row::profileId).toList());
        List<Change> rows = new ArrayList<>(found.size());
        for (Row r : found) {
            if (r.deleted()) {
                // 진짜 삭제는 다시 만든 적이 있어도 rebuild_version 0(proto ProfileRemove — 엣지는 > 0 인 Remove 를 무시한다)
                rows.add(new Change(r.version(), r.profileId(), true, r.name(), r.mergedFrom(), r.embedding(), List.of(),
                        0));
                continue;
            }
            List<float[]> sub = subs.getOrDefault(r.profileId(), List.of());
            if (r.rebuildVersion() != null && r.rebuildVersion() > from) {
                if (Embeddings.usableByEdge(r.embedding())) {
                    rows.add(rebuildRemove(r));   // 다시 만들기 쌍(클래스 설명) — 같은 version, Remove 먼저
                } else {
                    // 쌍은 sub_embeddings 를 모르는 옛 엣지용이라 embedding(필드 4)이 있어야 다시 만들 수 있다(적용 B) — 없으면 엣지에
                    // Remove 만 남아 그 사람이 사라진다. 그럴 바엔 쌍을 내지 않는다(뺀 후보의 벡터가 남는 쪽이 사람을 잃는 것보다 낫다).
                    log.warn("profile {} needs a rebuild but has no vector the edge can use -> sent as a plain upsert",
                            r.profileId());
                }
            }
            rows.add(new Change(r.version(), r.profileId(), false, r.name(), r.mergedFrom(), r.embedding(), sub,
                    r.rebuildVersion() == null ? 0 : r.rebuildVersion()));
        }
        // 프로필 변경과 version 순으로 합친다. 두 테이블의 version 은 같은 카운터에서 나와 겹치지 않고, 정렬은 순서를 지키므로
        // (stable) 다시 만들기 쌍(같은 version 의 Remove → Upsert)은 그대로 붙어 있다.
        rows.addAll(jdbc.sql(REMOVALS)
                .param("camera", cameraId).param("since", from).param("cutoff", cutoff)
                .query((rs, n) -> new Change(rs.getLong(1), rs.getString(2), true, null, List.<String>of(), new float[0],
                        List.<float[]>of(), 0))
                .list());
        rows.sort(java.util.Comparator.comparingLong(Change::version));
        boolean hasMore = cutoff != Long.MAX_VALUE && jdbc.sql(MORE.formatted(filter, REMOVAL_VALID))
                .param("camera", cameraId)
                .param("cutoff", cutoff)
                .query(Boolean.class)
                .single();
        List<Change> page = withinBytes(rows, pageBytes);
        if (page.size() < rows.size()) {
            hasMore = true;                          // 크기로 잘랐다 — 남은 version 은 다음 페이지
            rows = page;
        }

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

    /**
     * 응답 크기 예산 안의 앞부분 — version 묶음 단위로(같은 version 은 가르지 않음), 첫 묶음은 예산을 넘어도 싣는다.
     * 크기는 직렬화 크기의 근사(벡터 원소 4 B + 필드 여유)다.
     */
    static List<Change> withinBytes(List<Change> rows, long budget) {
        long total = 0;
        int end = 0;
        int i = 0;
        while (i < rows.size()) {
            int j = i;
            long group = 0;
            while (j < rows.size() && rows.get(j).version() == rows.get(i).version()) {
                group += approxBytes(rows.get(j));
                j++;
            }
            if (end > 0 && total + group > budget) {
                break;
            }
            total += group;
            end = j;
            i = j;
        }
        return end == rows.size() ? rows : rows.subList(0, end);
    }

    static long approxBytes(Change c) {
        long bytes = 32 + c.profileId().length() + (c.name() == null ? 0 : c.name().length() * 3L);
        for (String m : c.mergedFrom()) {
            bytes += 4 + m.length();
        }
        bytes += 8 + 4L * c.embedding().length;
        for (float[] sub : c.subEmbeddings()) {
            bytes += 8 + 4L * sub.length;
        }
        return bytes;
    }

    /** 프로필마다 하위 대표 벡터(클래스 설명): 최근부터, 엣지가 쓸 수 있는 것만 MAX_SUBS 개. */
    private Map<String, List<float[]>> subEmbeddings(List<String> profileIds) {
        Map<String, List<float[]>> subs = new HashMap<>();
        if (profileIds.isEmpty()) {
            return subs;
        }
        jdbc.sql(SUBS)
                .param("ids", profileIds)
                .param("scan", SUB_SCAN)
                .query(rs -> {
                    List<float[]> list = subs.computeIfAbsent(rs.getString("profile_id"), k -> new ArrayList<>());
                    float[] v = readReal(rs.getArray("embedding"));
                    if (list.size() < MAX_SUBS && Embeddings.usableByEdge(v)) {
                        list.add(v);
                    }
                });
        return subs;
    }

    /** 프로필 행 하나(저장 상태 그대로). rebuildVersion null = 뺀 적 없음. */
    private record Row(long version, String profileId, boolean deleted, String name, List<String> mergedFrom,
                       float[] embedding, Long rebuildVersion) {
    }

    /** 다시 만들기 쌍의 앞쪽: 같은 프로필·같은 version 의 Remove. 엣지는 응답 순서대로 적용한다. */
    private static Change rebuildRemove(Row upsert) {
        return new Change(upsert.version(), upsert.profileId(), true, null, List.of(), new float[0], List.of(),
                upsert.rebuildVersion());
    }

    private static Row row(ResultSet rs) throws SQLException {
        String[] merged = (String[]) rs.getArray("merged_from").getArray();
        long rebuild = rs.getLong("rebuild_version");
        Long rebuildVersion = rs.wasNull() ? null : rebuild;
        return new Row(
                rs.getLong("version"),
                rs.getString("profile_id"),
                rs.getBoolean("deleted"),
                rs.getString("name"),
                Arrays.asList(merged),
                readReal(rs.getArray("embedding")),
                rebuildVersion);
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
