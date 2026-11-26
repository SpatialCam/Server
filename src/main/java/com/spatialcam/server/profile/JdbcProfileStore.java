package com.spatialcam.server.profile;

import java.sql.Array;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.springframework.jdbc.core.SqlParameterValue;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.core.support.AbstractSqlTypeValue;
import org.springframework.stereotype.Repository;

import lombok.RequiredArgsConstructor;

@Repository
@RequiredArgsConstructor
public class JdbcProfileStore implements ProfileStore {

    private static final String PROFILE_SELECT = """
            select p.profile_id, p.camera_id, p.name, p.snapshot_key, p.version, p.created_at, p.updated_at,
                   coalesce(array_agg(distinct u.local_id) filter (where u.local_id is not null), '{}') as local_ids
            from profiles p
            left join unknowns u on u.profile_id = p.profile_id
            where not p.deleted
            """;

    /** 소유 범위: 그 사용자가 소유한 카메라 목록 (cameras_owner_idx). */
    private static final String OWNED_CAMERAS = "(select camera_id from cameras where owner_id = :owner)";

    private final JdbcClient jdbc;

    @Override
    public List<UnknownCandidate> listUnassignedUnknowns(long ownerId, int limit) {
        return jdbc.sql("""
                        select event_id, camera_id, local_id, detected_at, snapshot_key,
                               best_score, best_profile_id, profile_id
                        from unknowns
                        where profile_id is null and camera_id in %s
                        order by detected_at desc
                        limit :limit
                        """.formatted(OWNED_CAMERAS))
                .param("owner", ownerId)
                .param("limit", limit)
                .query((rs, n) -> candidate(rs, new float[0]))
                .list();
    }

    @Override
    public List<UnknownCandidate> lockUnknowns(long ownerId, Collection<String> eventIds) {
        // order by 가 for update 보다 먼저 적용된다 (LockRows 노드가 Sort 위) → 행을 항상 event_id 순으로 잠근다.
        // 없으면 실행계획(bitmap scan 등)에 따라 잠금 순서가 요청마다 달라질 수 있고, {a,b} 와 {b,a} 를
        // 동시에 등록하면 서로를 기다리는 교착 → Postgres 가 한쪽을 40P01 로 죽여 409 가 아니라 500 이 된다.
        // 소유 조건은 같은 문장의 서브쿼리 — 남의 Unknown 은 잠기지도 않고 결과에서 빠진다(서비스가 404).
        return jdbc.sql("""
                        select event_id, camera_id, local_id, detected_at, snapshot_key, embedding,
                               best_score, best_profile_id, profile_id
                        from unknowns
                        where event_id in (:ids) and camera_id in %s
                        order by event_id
                        for update
                        """.formatted(OWNED_CAMERAS))
                .param("ids", eventIds)
                .param("owner", ownerId)
                .query((rs, n) -> candidate(rs, readReal(rs.getArray("embedding"))))
                .list();
    }

    @Override
    public Optional<String> lockProfileCamera(long ownerId, String profileId) {
        return jdbc.sql("""
                        select camera_id from profiles
                        where profile_id = :id and not deleted and camera_id in %s
                        for update
                        """.formatted(OWNED_CAMERAS))
                .param("id", profileId)
                .param("owner", ownerId)
                .query(String.class)
                .optional();
    }

    @Override
    public long nextVersion(String cameraId) {
        return jdbc.sql("""
                        insert into camera_profile_versions (camera_id, version) values (:camera, 1)
                        on conflict (camera_id) do update set version = camera_profile_versions.version + 1
                        returning version
                        """)
                .param("camera", cameraId)
                .query(Long.class)
                .single();
    }

    @Override
    public void insertProfile(String profileId, String cameraId, String name,
                              float[] embedding, String snapshotKey, long version) {
        jdbc.sql("""
                        insert into profiles (profile_id, camera_id, name, embedding, snapshot_key, version)
                        values (:id, :camera, :name, :embedding, :snapshot, :version)
                        """)
                .param("id", profileId)
                .param("camera", cameraId)
                .param("name", name)
                .param("embedding", realArray(embedding))
                .param("snapshot", snapshotKey, Types.VARCHAR)
                .param("version", version)
                .update();
    }

    @Override
    public int assignUnknowns(Collection<String> eventIds, String profileId) {
        return jdbc.sql("""
                        update unknowns set profile_id = :profile
                        where event_id in (:ids) and profile_id is null
                        """)
                .param("profile", profileId)
                .param("ids", eventIds)
                .update();
    }

    @Override
    public List<UnknownCandidate> unknownsOf(String profileId) {
        return jdbc.sql("""
                        select event_id, camera_id, local_id, detected_at, snapshot_key, embedding,
                               best_score, best_profile_id, profile_id
                        from unknowns
                        where profile_id = :profile
                        order by detected_at desc
                        """)
                .param("profile", profileId)
                .query((rs, n) -> candidate(rs, readReal(rs.getArray("embedding"))))
                .list();
    }

    @Override
    public void updateName(String profileId, String name, long version) {
        jdbc.sql("update profiles set name = :name, version = :version, updated_at = now() where profile_id = :id")
                .param("name", name)
                .param("version", version)
                .param("id", profileId)
                .update();
    }

    @Override
    public void updateRepresentation(String profileId, float[] embedding, String snapshotKey, long version) {
        jdbc.sql("""
                        update profiles set embedding = :embedding, snapshot_key = :snapshot,
                                            version = :version, updated_at = now()
                        where profile_id = :id
                        """)
                .param("embedding", realArray(embedding))
                .param("snapshot", snapshotKey, Types.VARCHAR)
                .param("version", version)
                .param("id", profileId)
                .update();
    }

    @Override
    public void markDeleted(String profileId, long version) {
        jdbc.sql("""
                        update profiles set deleted = true, name = null, embedding = null, snapshot_key = null,
                                            version = :version, updated_at = now()
                        where profile_id = :id
                        """)
                .param("version", version)
                .param("id", profileId)
                .update();
        // 사람을 식별하는 특징 벡터는 서버 어디에도 남기지 않는다 (감지 기록·스냅샷은 이벤트 이력으로 남음)
        jdbc.sql("update unknowns set embedding = null where profile_id = :id")
                .param("id", profileId)
                .update();
    }

    @Override
    public Optional<Profile> findProfile(String profileId) {
        return jdbc.sql(PROFILE_SELECT + " and p.profile_id = :id group by p.profile_id")
                .param("id", profileId)
                .query((rs, n) -> profile(rs))
                .optional();
    }

    @Override
    public List<Profile> listProfiles(long ownerId) {
        return jdbc.sql(PROFILE_SELECT + " and p.camera_id in " + OWNED_CAMERAS
                        + " group by p.profile_id order by p.created_at")
                .param("owner", ownerId)
                .query((rs, n) -> profile(rs))
                .list();
    }

    /**
     * 한 문장으로 전부 푼다 (후보마다 조회하는 N+1 회피). (camera_id, ref) 쌍은 VALUES 목록으로 넘긴다 — Object[] 원소의
     * 컬렉션은 Spring 이 "(?, ?), (?, ?)" 로 펼친다.
     * alias 는 피드와 같은 규칙: (camera_id, local_id) 의 <b>최신 감지 행 자체</b>(unknowns_camera_local_idx, 동시각은
     * event_id 로 결정)를 고른 뒤 그 행의 프로필을 본다. 최신 행이 미할당이거나 삭제된 프로필이면 못 푼다 — 예전 링크로
     * 되돌아가지 않는다(엣지가 재시작 후 번호를 재사용하면 최신 행이 지금 그 번호의 사람이다, V3 주석).
     * direct 는 삭제된 프로필도 잡아서 "서버 id 였다" 는 사실은 남기고 이름만 비운다(tombstone 은 name 이 이미 null).
     * 두 조인 모두 프로필의 카메라를 후보의 카메라로 한정한다(프로필은 카메라별).
     */
    @Override
    public Map<SuggestionRef, SuggestionTarget> resolveSuggestions(long ownerId, Collection<SuggestionRef> refs) {
        Map<SuggestionRef, SuggestionTarget> targets = new HashMap<>();
        if (refs.isEmpty()) {
            return targets;
        }
        List<Object[]> pairs = refs.stream().distinct().map(r -> new Object[] {r.cameraId(), r.id()}).toList();
        jdbc.sql("""
                        select k.camera_id, k.ref,
                               d.profile_id as direct_id, d.name as direct_name,
                               a.profile_id as alias_id, a.name as alias_name
                        from (values :pairs) as k(camera_id, ref)
                        left join profiles d on d.profile_id = k.ref and d.camera_id = k.camera_id
                        left join lateral (
                               select u.profile_id from unknowns u
                               where u.camera_id = k.camera_id and u.local_id = k.ref
                               order by u.detected_at desc, u.event_id desc
                               limit 1) lu on true
                        left join profiles a
                               on a.profile_id = lu.profile_id and a.camera_id = k.camera_id and not a.deleted
                        where k.camera_id in %s
                          and (d.profile_id is not null or a.profile_id is not null)
                        """.formatted(OWNED_CAMERAS))
                .param("pairs", pairs)
                .param("owner", ownerId)
                .query(rs -> {
                    SuggestionRef ref = new SuggestionRef(rs.getString("camera_id"), rs.getString("ref"));
                    String directId = rs.getString("direct_id");
                    targets.put(ref, directId != null
                            ? new SuggestionTarget(directId, rs.getString("direct_name"), true)
                            : new SuggestionTarget(rs.getString("alias_id"), rs.getString("alias_name"), false));
                });
        return targets;
    }

    // ------------------------------------------------------------------ 매핑

    private static UnknownCandidate candidate(ResultSet rs, float[] embedding) throws SQLException {
        float best = rs.getFloat("best_score");
        boolean bestMissing = rs.wasNull();   // wasNull 은 '직전에 읽은 컬럼' 기준 — 다른 컬럼을 읽기 전에 확인
        return new UnknownCandidate(
                rs.getString("event_id"),
                rs.getString("camera_id"),
                rs.getString("local_id"),
                instant(rs, "detected_at"),
                rs.getString("snapshot_key"),
                embedding,
                bestMissing ? -1f : best,
                rs.getString("best_profile_id"),
                rs.getString("profile_id"));
    }

    private static Profile profile(ResultSet rs) throws SQLException {
        String[] localIds = (String[]) rs.getArray("local_ids").getArray();
        return new Profile(
                rs.getString("profile_id"),
                rs.getString("camera_id"),
                rs.getString("name"),
                rs.getString("snapshot_key"),
                rs.getLong("version"),
                Arrays.asList(localIds),
                instant(rs, "created_at"),
                instant(rs, "updated_at"));
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        OffsetDateTime t = rs.getObject(column, OffsetDateTime.class);
        return t == null ? null : t.toInstant();
    }

    /** real[] → float[]. pgjdbc 는 float4[] 를 Float[] 로 돌려준다. null 이면 길이 0. */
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

    /** float[] → real[] (JDBC 표준 createArrayOf, JdbcUnknownStore 와 같은 방식). 비면 SQL NULL. */
    private static SqlParameterValue realArray(float[] values) {
        if (values == null || values.length == 0) {
            return new SqlParameterValue(Types.ARRAY, null);
        }
        Float[] boxed = new Float[values.length];
        for (int i = 0; i < values.length; i++) {
            boxed[i] = values[i];
        }
        return new SqlParameterValue(Types.ARRAY, new AbstractSqlTypeValue() {
            @Override
            protected Object createTypeValue(Connection con, int sqlType, String typeName) throws SQLException {
                return con.createArrayOf("float4", boxed);
            }
        });
    }
}