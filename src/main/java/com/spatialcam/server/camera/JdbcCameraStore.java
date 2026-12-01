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

    @Override
    public boolean insertIfAbsent(String cameraId, String secretHash) {
        return jdbc.sql("""
                        insert into cameras (camera_id, secret_hash) values (:cameraId, :secretHash)
                        on conflict (camera_id) do nothing
                        """)
                .param("cameraId", cameraId)
                .param("secretHash", secretHash)
                .update() == 1;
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
