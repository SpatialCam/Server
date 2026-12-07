package com.spatialcam.server.profile;

import java.sql.Array;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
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

/**
 * Postgres 구현.
 *
 * <p>스키마 주의(V19): profiles.snapshot_event_id → unknowns, unknowns.profile_id·detached_from → profiles 로 FK 가 순환한다(모두
 * NO ACTION). 지금은 두 표 모두 행을 지우지 않아(tombstone·as-of 근거) 문제없다. 나중에 실제 삭제를 넣으면 참조를 먼저 비우는 순서와
 * detached_from·snapshot_event_id 인덱스(참조 검사용)를 함께 정할 것. (이 메모는 마이그레이션 파일에 두지 않는다 — 적용된 파일의
 * 주석을 바꾸면 Flyway checksum 이 달라진다.)
 */
@Repository
@RequiredArgsConstructor
public class JdbcProfileStore implements ProfileStore {

    private static final String PROFILE_SELECT = """
            select p.profile_id, p.camera_id, p.name, p.snapshot_key, p.version, p.created_at, p.updated_at,
                   p.snapshot_event_id, p.snapshot_crop_x, p.snapshot_crop_y, p.snapshot_crop_w, p.snapshot_crop_h,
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
                        select event_id, camera_id, local_id, detected_at,
                               case when snapshot_status = 'deleted' then null else snapshot_key end as snapshot_key,
                               best_score, best_profile_id, profile_id, detached_from
                        from unknowns
                        where profile_id is null and snapshot_status <> 'deleted' and camera_id in %s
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
        // 이벤트를 지운 이름 없는 후보(profile_id 없음 + 'deleted', DetectionRemoval)도 없는 것과 같다 — 등록·합치기 대상이 아니다.
        // 사진 키는 지우기로 한 사진이면 null 로 읽는다(아직 스토리지에 남아 있어도 대표 사진으로 고르거나 링크를 내지 않게).
        return jdbc.sql("""
                        select event_id, camera_id, local_id, detected_at,
                               case when snapshot_status = 'deleted' then null else snapshot_key end as snapshot_key, embedding,
                               best_score, best_profile_id, profile_id, detached_from
                        from unknowns
                        where event_id in (:ids) and camera_id in %s
                          and not (profile_id is null and snapshot_status = 'deleted')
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
                        update unknowns set profile_id = :profile, detached_from = null
                        where event_id in (:ids) and profile_id is null
                        """)
                .param("profile", profileId)
                .param("ids", eventIds)
                .update();
    }

    @Override
    public List<UnknownCandidate> unknownsOf(String profileId) {
        return jdbc.sql("""
                        select event_id, camera_id, local_id, detected_at,
                               case when snapshot_status = 'deleted' then null else snapshot_key end as snapshot_key, embedding,
                               best_score, best_profile_id, profile_id, detached_from
                        from unknowns
                        where profile_id = :profile and snapshot_status <> 'deleted'
                        order by detected_at desc
                        """)
                .param("profile", profileId)
                .query((rs, n) -> candidate(rs, readReal(rs.getArray("embedding"))))
                .list();
    }

    @Override
    public int detachUnknown(String eventId, String profileId) {
        return jdbc.sql("""
                        update unknowns set profile_id = null, detached_from = :profile,
                               embedding = case when snapshot_status = 'deleted' then null else embedding end
                        where event_id = :id and profile_id = :profile
                        """)
                .param("id", eventId)
                .param("profile", profileId)
                .update();
    }

    @Override
    public void markRebuild(String profileId, long version) {
        jdbc.sql("update profiles set rebuild_version = :version where profile_id = :id")
                .param("version", version)
                .param("id", profileId)
                .update();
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
    public void updateRepresentation(String profileId, float[] embedding, String snapshotKey, String snapshotEventId,
                                     long version) {
        jdbc.sql("""
                        update profiles set embedding = :embedding, snapshot_key = :snapshot,
                                            snapshot_event_id = :pin, version = :version, updated_at = now(),
                                            snapshot_crop_x = case when snapshot_key is not distinct from :snapshot then snapshot_crop_x end,
                                            snapshot_crop_y = case when snapshot_key is not distinct from :snapshot then snapshot_crop_y end,
                                            snapshot_crop_w = case when snapshot_key is not distinct from :snapshot then snapshot_crop_w end,
                                            snapshot_crop_h = case when snapshot_key is not distinct from :snapshot then snapshot_crop_h end
                        where profile_id = :id
                        """)
                .param("embedding", realArray(embedding))
                .param("snapshot", snapshotKey, Types.VARCHAR)
                .param("pin", snapshotEventId, Types.VARCHAR)
                .param("version", version)
                .param("id", profileId)
                .update();
    }

    @Override
    public void updateCrop(String profileId, SnapshotCrop crop) {
        jdbc.sql("""
                        update profiles set snapshot_crop_x = :x, snapshot_crop_y = :y, snapshot_crop_w = :w,
                                            snapshot_crop_h = :h, updated_at = now()
                        where profile_id = :id
                        """)
                .param("x", crop == null ? null : crop.x(), Types.DOUBLE)
                .param("y", crop == null ? null : crop.y(), Types.DOUBLE)
                .param("w", crop == null ? null : crop.w(), Types.DOUBLE)
                .param("h", crop == null ? null : crop.h(), Types.DOUBLE)
                .param("id", profileId)
                .update();
    }

    @Override
    public float[] storedEmbedding(String profileId) {
        return jdbc.sql("select embedding from profiles where profile_id = :id")
                .param("id", profileId)
                .query((rs, n) -> readReal(rs.getArray("embedding")))
                .optional()
                .orElse(new float[0]);
    }

    @Override
    public void updateSnapshot(String profileId, String snapshotKey, String snapshotEventId) {
        jdbc.sql("""
                        update profiles set snapshot_key = :snapshot, snapshot_event_id = :pin, updated_at = now(),
                                            snapshot_crop_x = case when snapshot_key is not distinct from :snapshot then snapshot_crop_x end,
                                            snapshot_crop_y = case when snapshot_key is not distinct from :snapshot then snapshot_crop_y end,
                                            snapshot_crop_w = case when snapshot_key is not distinct from :snapshot then snapshot_crop_w end,
                                            snapshot_crop_h = case when snapshot_key is not distinct from :snapshot then snapshot_crop_h end
                        where profile_id = :id
                        """)
                .param("snapshot", snapshotKey, Types.VARCHAR)
                .param("pin", snapshotEventId, Types.VARCHAR)
                .param("id", profileId)
                .update();
    }

    @Override
    public List<UnknownCandidate> linkedCandidates(String profileId) {
        return jdbc.sql("""
                        select event_id, camera_id, local_id, detected_at,
                               case when snapshot_status = 'deleted' then null else snapshot_key end as snapshot_key,
                               best_score, best_profile_id, profile_id, detached_from
                        from unknowns
                        where profile_id = :profile
                        order by detected_at desc, event_id desc
                        """)
                .param("profile", profileId)
                .query((rs, n) -> candidate(rs, new float[0]))
                .list();
    }

    @Override
    public Optional<String> profileCamera(long ownerId, String profileId) {
        return jdbc.sql("""
                        select camera_id from profiles
                        where profile_id = :id and not deleted and camera_id in %s
                        """.formatted(OWNED_CAMERAS))
                .param("id", profileId)
                .param("owner", ownerId)
                .query(String.class)
                .optional();
    }

    @Override
    public void markDeleted(String profileId, long version) {
        jdbc.sql("""
                        update profiles set deleted = true, name = null, embedding = null, snapshot_key = null,
                                            snapshot_event_id = null, snapshot_crop_x = null, snapshot_crop_y = null,
                                            snapshot_crop_w = null, snapshot_crop_h = null,
                                            version = :version, updated_at = now()
                        where profile_id = :id
                        """)
                .param("version", version)
                .param("id", profileId)
                .update();
        // 사람을 식별하는 특징 벡터는 서버 어디에도 남기지 않는다. 얼굴 사진·events.raw 의 사본은 DetectionEraser 가
        // 같은 트랜잭션에서 지운다(V12). 감지 행 자체(로컬 id·시각·프로필 연결)는 as-of 해석의 근거라 남긴다
        jdbc.sql("update unknowns set embedding = null where profile_id = :id")
                .param("id", profileId)
                .update();
    }

    @Override
    public List<String> linkedDetections(String profileId) {
        return jdbc.sql("select event_id from unknowns where profile_id = :id order by event_id")
                .param("id", profileId)
                .query(String.class)
                .list();
    }

    @Override
    public Optional<byte[]> rawEvent(String eventId) {
        // 감지 행과 같은 카메라의 이벤트만(심층 방어 — JdbcUnknownStore 와 같은 조건)
        return jdbc.sql("""
                        select e.raw from events e
                        join unknowns u on u.event_id = e.event_id and u.camera_id = e.camera_id
                        where e.event_id = :id
                        """)
                .param("id", eventId)
                .query(byte[].class)
                .optional();
    }

    @Override
    public void replaceRaw(String eventId, byte[] raw) {
        jdbc.sql("""
                        update events e set raw = :raw
                        where e.event_id = :id
                          and exists (select 1 from unknowns u where u.event_id = e.event_id and u.camera_id = e.camera_id)
                        """)
                .param("raw", raw)
                .param("id", eventId)
                .update();
    }

    /**
     * 키가 비어 있어도 materializer 의 키 규칙(snapshots/&lt;event_id&gt;.jpg)으로 채운다 — 업로드(put)는 성공했는데 키를 적기 전에
     * timeout·종료된 경우 스토리지에 사진이 키 없이 남는다. 채워 두면 purge 가 항상 그 키로 DeleteObject 를 보낸다(없으면 그냥 성공).
     */
    @Override
    public void markDetectionErased(String eventId) {
        jdbc.sql("""
                        update unknowns set snapshot_status = 'deleted', embedding = null,
                                            snapshot_key = coalesce(snapshot_key, 'snapshots/' || event_id || '.jpg')
                        where event_id = :id
                        """)
                .param("id", eventId)
                .update();
    }

    @Override
    public List<String> detectionsToErase(int limit) {
        return jdbc.sql("""
                        select u.event_id from unknowns u
                        join profiles p on p.profile_id = u.profile_id
                        where p.deleted and u.snapshot_status <> 'deleted'
                        order by u.event_id
                        limit :limit
                        """)
                .param("limit", limit)
                .query(String.class)
                .list();
    }

    @Override
    public List<ErasedSnapshot> snapshotsToPurge(int limit) {
        return jdbc.sql("""
                        select event_id, snapshot_key from unknowns
                        where snapshot_status = 'deleted' and snapshot_key is not null
                        order by event_id
                        limit :limit
                        """)
                .param("limit", limit)
                .query((rs, n) -> new ErasedSnapshot(rs.getString("event_id"), rs.getString("snapshot_key")))
                .list();
    }

    @Override
    public void clearPurgedSnapshot(String eventId, String objectKey) {
        jdbc.sql("""
                        update unknowns set snapshot_key = null
                        where event_id = :id and snapshot_status = 'deleted' and snapshot_key = :key
                        """)
                .param("id", eventId)
                .param("key", objectKey)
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
     * 한 문장으로 전부 푼다 (후보마다 조회하는 N+1 회피). (camera_id, ref, as_of) 묶음은 VALUES 목록으로 넘긴다 —
     * Object[] 원소의 컬렉션은 Spring 이 "(?, ?, ?), (?, ?, ?)" 로 펼친다. 규칙은 {@link LocalIdResolution} (피드와 공통):
     * 기준 시각 = 후보의 감지 시각, 대상 = 사람(후보는 사람 Re-ID 에서만 생긴다). 결과에 행 번호(i)를 실어 입력 순서로
     * 되짚는다 — VALUES 의 시각을 다시 읽어 키를 만들면 정밀도·시간대 표현 차이로 어긋날 수 있다.
     * deleted = direct 가 삭제된 프로필이거나, as-of 규칙이 고른 감지 행이 삭제된 프로필에 묶여 있음(그 행은 삭제 때 얼굴 사진·
     * 벡터가 지워진 후보다) — 서비스가 제안 전체를 숨긴다.
     */
    @Override
    public Map<SuggestionRef, SuggestionTarget> resolveSuggestions(long ownerId, Collection<SuggestionRef> refs) {
        Map<SuggestionRef, SuggestionTarget> targets = new HashMap<>();
        if (refs.isEmpty()) {
            return targets;
        }
        List<SuggestionRef> distinct = refs.stream().distinct().toList();
        List<Object[]> keys = new ArrayList<>(distinct.size());
        for (int i = 0; i < distinct.size(); i++) {
            SuggestionRef r = distinct.get(i);
            keys.add(new Object[] {i, r.cameraId(), r.id(), OffsetDateTime.ofInstant(r.asOf(), ZoneOffset.UTC)});
        }
        jdbc.sql("""
                        select k.i, who.profile_id, who.name, coalesce(who.direct, false) as direct,
                               tgt.event_id as target_event_id,
                               coalesce(who.deleted, false)
                                 or exists(select 1 from profiles gone
                                           where gone.profile_id = tgt.profile_id and gone.deleted) as deleted
                        from (values :keys) as k(i, camera_id, ref, as_of)
                        %s
                        left join lateral (%s) tgt on true
                        where k.camera_id in %s
                          and (who.profile_id is not null or tgt.event_id is not null)
                        """.formatted(
                                LocalIdResolution.join("who", "k.camera_id", "k.ref",
                                        String.valueOf(LocalIdResolution.PERSON_CLASS_ID),
                                        "cast(k.as_of as timestamptz)"),
                                LocalIdResolution.latestDetection("k.camera_id", "k.ref", "cast(k.as_of as timestamptz)"),
                                OWNED_CAMERAS))
                .param("keys", keys)
                .param("owner", ownerId)
                .query(rs -> {
                    boolean direct = rs.getBoolean("direct");
                    targets.put(distinct.get(rs.getInt("i")), new SuggestionTarget(
                            rs.getString("profile_id"), rs.getString("name"), direct,
                            direct ? null : rs.getString("target_event_id"), rs.getBoolean("deleted")));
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
                rs.getString("profile_id"),
                rs.getString("detached_from"));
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
                instant(rs, "updated_at"),
                rs.getString("snapshot_event_id"),
                crop(rs));
    }

    private static SnapshotCrop crop(ResultSet rs) throws SQLException {
        double x = rs.getDouble("snapshot_crop_x");
        if (rs.wasNull()) {
            return null;
        }
        return new SnapshotCrop(x, rs.getDouble("snapshot_crop_y"), rs.getDouble("snapshot_crop_w"),
                rs.getDouble("snapshot_crop_h"));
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