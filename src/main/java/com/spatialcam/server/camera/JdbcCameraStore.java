package com.spatialcam.server.camera;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;

import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import com.spatialcam.server.auth.CameraCredentials;
import com.spatialcam.server.device.DeviceCredentialStore;

/**
 * cameras 테이블. 세 포트를 구현한다: 카메라 업무용 {@link CameraStore}, auth 가 정의한
 * {@link CameraCredentials}(비밀번호 찾기용 — "주인 있는 카메라의 비밀번호 해시와 주인 아이디"), device 가 정의한
 * {@link DeviceCredentialStore}(엣지 gRPC 기기 인증 — 비밀번호 해시와 마지막 연결 시각만).
 */
@Repository
@RequiredArgsConstructor
public class JdbcCameraStore implements CameraStore, CameraCredentials, DeviceCredentialStore {

    private final JdbcClient jdbc;

    /** 출고 직렬화 advisory lock 네임스페이스("SC" + 2 — EventTagService.NAME_ERASURE_LOCK 이 + 1). */
    static final int PROVISION_LOCK = 0x5343_0002;

    /**
     * '-' 경계 접두어 관계(양방향). starts_with = 대소문자·바이트 그대로 비교 — LIKE 는 id 에 허용된 '_' 가 와일드카드라 쓰지 않는다.
     */
    private static final String OVERLAPS = """
            select exists(select 1 from cameras
                          where starts_with(:cameraId, camera_id || '-') or starts_with(camera_id, :cameraId || '-'))
            """;

    /**
     * 겹침은 두 행 사이의 조건이라 유니크 제약으로 막을 수 없고, 검사 → insert 사이에 다른 출고가 끼면(READ COMMITTED 의 각자
     * 스냅샷) "cam-1" 과 "cam-1-2" 가 동시에 들어간다. 그래서 출고 전체를 트랜잭션 advisory lock 하나로 직렬화한다: 잠금을 얻은
     * 뒤의 검사 문장은 새 스냅샷이라 먼저 끝난 출고(커밋됨)를 본다. 이 정확성은 READ COMMITTED 의 문장별 스냅샷에 기댄다 —
     * 바깥을 REPEATABLE READ 이상의 트랜잭션으로 감싸면 스냅샷이 잠금 전에 고정돼 먼저 커밋된 출고를 못 보고 깨진다.
     * 출고는 운영자가 가끔 하는 일이라 전역 잠금 비용이 없다.
     * cameras 에 행을 만드는 다른 경로는 없다(claim·인증은 기존 행만 읽고 고친다). bcrypt 는 호출자가 잠금 밖에서 한다.
     */
    @Override
    @Transactional
    public Provision provision(String cameraId, String secretHash) {
        jdbc.sql("select pg_advisory_xact_lock(:ns, 0)").param("ns", PROVISION_LOCK).query().singleRow();
        if (jdbc.sql("select exists(select 1 from cameras where camera_id = :cameraId)")
                .param("cameraId", cameraId).query(Boolean.class).single()) {
            return Provision.DUPLICATE;
        }
        if (jdbc.sql(OVERLAPS).param("cameraId", cameraId).query(Boolean.class).single()) {
            return Provision.OVERLAPS;
        }
        jdbc.sql("insert into cameras (camera_id, secret_hash) values (:cameraId, :secretHash)")
                .param("cameraId", cameraId)
                .param("secretHash", secretHash)
                .update();
        return Provision.CREATED;
    }

    /** 자기 조인 — 카메라 수(가정 단위 수십~수천)에서만 쓰는 기동 1회 점검이라 인덱스를 두지 않는다. */
    @Override
    public List<String[]> overlappingPairs(int limit) {
        return jdbc.sql("""
                        select a.camera_id as parent, b.camera_id as child
                        from cameras a join cameras b on starts_with(b.camera_id, a.camera_id || '-')
                        order by a.camera_id, b.camera_id
                        limit :limit
                        """)
                .param("limit", limit)
                .query((rs, n) -> new String[] {rs.getString("parent"), rs.getString("child")})
                .list();
    }

    @Override
    public Optional<CameraRow> lockForClaim(String cameraId) {
        return jdbc.sql("""
                        select camera_id, secret_hash, owner_id, claimed_at, last_seen_at from cameras
                        where camera_id = :cameraId
                        for update
                        """)
                .param("cameraId", cameraId)
                .query((rs, n) -> new CameraRow(rs.getString("camera_id"), rs.getString("secret_hash"),
                        rs.getObject("owner_id", Long.class), instant(rs, "claimed_at"), instant(rs, "last_seen_at")))
                .optional();
    }

    @Override
    public void assignOwner(String cameraId, long ownerId, Instant claimedAt) {
        jdbc.sql("update cameras set owner_id = :ownerId, claimed_at = :claimedAt where camera_id = :cameraId")
                .param("ownerId", ownerId)
                .param("claimedAt", OffsetDateTime.ofInstant(claimedAt, ZoneOffset.UTC), Types.TIMESTAMP_WITH_TIMEZONE)
                .param("cameraId", cameraId)
                .update();
    }

    @Override
    public Optional<Long> ownerOf(String cameraId) {
        return jdbc.sql("select owner_id from cameras where camera_id = :cameraId and owner_id is not null")
                .param("cameraId", cameraId)
                .query(Long.class)
                .optional();
    }

    @Override
    public List<Camera> listByOwner(long ownerId) {
        return jdbc.sql("""
                        select camera_id, claimed_at, last_seen_at from cameras where owner_id = :ownerId
                        order by claimed_at, camera_id
                        """)
                .param("ownerId", ownerId)
                .query((rs, n) -> new Camera(rs.getString("camera_id"), instant(rs, "claimed_at"),
                        instant(rs, "last_seen_at")))
                .list();
    }

    @Override
    public Optional<String> secretHash(String cameraId) {
        return jdbc.sql("select secret_hash from cameras where camera_id = :cameraId")
                .param("cameraId", cameraId)
                .query(String.class)
                .optional();
    }

    @Override
    public boolean touchLastSeen(String cameraId, Instant now, Duration minInterval) {
        OffsetDateTime at = OffsetDateTime.ofInstant(now, ZoneOffset.UTC);
        return jdbc.sql("""
                        update cameras set last_seen_at = :now
                        where camera_id = :cameraId and (last_seen_at is null or last_seen_at <= :threshold)
                        """)
                .param("now", at, Types.TIMESTAMP_WITH_TIMEZONE)
                .param("threshold", at.minus(minInterval), Types.TIMESTAMP_WITH_TIMEZONE)
                .param("cameraId", cameraId)
                .update() == 1;
    }

    @Override
    public Optional<ClaimedCamera> findClaimed(String cameraId) {
        return jdbc.sql("""
                        select c.camera_id, c.secret_hash, u.username
                        from cameras c join users u on u.id = c.owner_id
                        where c.camera_id = :cameraId
                        """)
                .param("cameraId", cameraId)
                .query((rs, n) -> new ClaimedCamera(rs.getString("camera_id"), rs.getString("secret_hash"),
                        rs.getString("username")))
                .optional();
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        OffsetDateTime t = rs.getObject(column, OffsetDateTime.class);
        return t == null ? null : t.toInstant();
    }
}
