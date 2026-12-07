package com.spatialcam.server.storage;

import java.time.Duration;
import java.util.List;
import java.util.Objects;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import lombok.RequiredArgsConstructor;

/**
 * 오브젝트 스토리지 삭제 대기열(V22 storage_deletions). 행을 지우는 쪽이 <b>같은 트랜잭션에서</b> 지울 key 를 적고, 커밋 뒤
 * {@link StoragePurger} 가 실제로 지운다. 롤백되면 적은 것도 같이 사라진다 — 커밋되지 않은 삭제로 오브젝트가 지워지는 일이 없다.
 *
 * <p><b>잠금 key 는 필수</b>다(검토 12-07): purger 는 "살아 있는 행 없음 확인 → 오브젝트 삭제" 를 그 advisory lock 안에서 한다.
 * 그것만으로 안전하려면 종류마다 아래 조건이 지켜져야 한다 — <b>key 를 적는 코드를 넣을 때 이 조건을 먼저 확인할 것</b>.
 * <ul>
 *   <li><b>조각(SEGMENT)</b>: 수신이 "오브젝트 put → 행 insert" 를 같은 잠금(run 잠금) 안에서 한다(SegmentIngest). 그래서 재전송으로
 *       되살아난 key 는 purger 가 행을 보고 지우지 않는다.</li>
 *   <li><b>클립·대표 프레임(CLIP·KEYFRAME)</b>: 수신의 put 은 잠금 <b>밖</b>이다(최대 512 MB 업로드 동안 커넥션을 잡지 않으려고).
 *       그래서 조건이 다르다: <b>대기열에 적힌 key 는, 그 뒤의 어떤 수신도 그 key 를 가리키는 행을 다시 쓰지 못할 때만 적는다.</b>
 *       <ul>
 *         <li>CLIP: 대표 이벤트와 헤더의 모든 연결 이벤트가 지워진(V23 deleted_events) 클립만. 기록은 영구이고 재전송 헤더의 목록은
 *             바뀌지 않으므로 그 클립의 {@code ClipStore.save} 는 언제나 행을 쓰지 않는다.</li>
 *         <li>KEYFRAME: 대표 이벤트가 지워진 클립만. 그 뒤의 save 는 keyframe_key 를 항상 null 로 쓴다.</li>
 *       </ul>
 *       대표가 지워지지 않은 클립의 key 를 적으면(예: 연결 이벤트만 전부 지워짐) 깨진다 — 재전송 put → purger 삭제 → save 가 행을
 *       쓰면 행은 있는데 오브젝트가 없다.</li>
 * </ul>
 */
@Repository
@RequiredArgsConstructor
public class StorageDeletions {

    /** 지우기 직전 살아 있는 행을 확인할 표를 정한다. */
    public enum Kind {
        SEGMENT("segment"), CLIP("clip"), KEYFRAME("keyframe"), SNAPSHOT("snapshot");

        private final String db;

        Kind(String db) {
            this.db = db;
        }

        String db() {
            return db;
        }

        static Kind of(String db) {
            for (Kind k : values()) {
                if (k.db.equals(db)) {
                    return k;
                }
            }
            return null;   // 모르는 종류(더 새 버전이 적은 행) — purger 가 지우지 않고 뒤로 미룬다
        }
    }

    /**
     * @param prefix  key 가 접두어면 true(그 아래 전부)
     * @param kind    모르는 종류면 null
     * @param cameraId·runId 조각일 때 그 run, 아니면 null
     */
    public record Pending(long id, String objectKey, boolean prefix, Kind kind, String lockKey, String cameraId,
                          String runId, int attempts) {
    }

    /** 관찰용: 대기 건수와 가장 오래된 것의 나이(초, 없으면 0). */
    public record Backlog(long pending, long oldestAgeSec) {
    }

    private static final String ENQUEUE = """
            insert into storage_deletions (object_key, is_prefix, kind, lock_key, camera_id, run_id)
            values (:key, :prefix, :kind, :lock, :camera, :run)
            on conflict (object_key, is_prefix) do update set
                kind = excluded.kind, lock_key = excluded.lock_key, camera_id = excluded.camera_id,
                run_id = excluded.run_id, attempts = 0, next_attempt_at = now()
            """;

    private final JdbcClient jdbc;

    /** 조각 오브젝트 하나. 호출자의 트랜잭션 안에서. 이미 적힌 key 면 내용을 새로 쓰고 바로 다시 시도하게 한다(멱등). */
    public void enqueueSegment(String cameraId, String runId, String objectKey, String lockKey) {
        insert(Kind.SEGMENT, objectKey, false, lockKey, Objects.requireNonNull(cameraId), Objects.requireNonNull(runId));
    }

    /** 조각 run 전체(접두어 아래 모두) — 그 run 에 행이 하나도 없을 때만 적는다. */
    public void enqueueRun(String cameraId, String runId, String prefix, String lockKey) {
        insert(Kind.SEGMENT, prefix, true, lockKey, Objects.requireNonNull(cameraId), Objects.requireNonNull(runId));
    }

    /** 조각이 아닌 key 하나(클립·대표 프레임·스냅샷). 잠금 key 는 그 key 를 되살릴 수 있는 수신 경로와 같은 것이어야 한다. */
    public void enqueue(Kind kind, String objectKey, String lockKey) {
        if (kind == Kind.SEGMENT) {
            throw new IllegalArgumentException("segments are enqueued with their run (enqueueSegment/enqueueRun)");
        }
        insert(kind, objectKey, false, lockKey, null, null);
    }

    private void insert(Kind kind, String objectKey, boolean prefix, String lockKey, String cameraId, String runId) {
        if (lockKey == null || lockKey.isBlank()) {
            throw new IllegalArgumentException("a storage deletion needs a lock key");
        }
        jdbc.sql(ENQUEUE)
                .param("key", objectKey).param("prefix", prefix).param("kind", kind.db()).param("lock", lockKey)
                .param("camera", cameraId, java.sql.Types.VARCHAR).param("run", runId, java.sql.Types.VARCHAR).update();
    }

    /**
     * 지금 시도할 것. 실패한 적 없는 것 먼저(계속 실패하는 항목이 새 항목을 밀어내지 않게 — 검토 12-07 S5), 그다음 오래 기다린 순,
     * 같은 트랜잭션에서 적힌 것은 적힌 순(SegmentGc 는 run 접두어를 key 들보다 먼저 적는다 → 접두어가 먼저 처리된다).
     */
    List<Pending> due(int limit) {
        return jdbc.sql("""
                        select id, object_key, is_prefix, kind, lock_key, camera_id, run_id, attempts from storage_deletions
                        where next_attempt_at <= now()
                        order by attempts, next_attempt_at, id limit :limit
                        """)
                .param("limit", limit)
                .query((rs, n) -> new Pending(rs.getLong("id"), rs.getString("object_key"), rs.getBoolean("is_prefix"),
                        Kind.of(rs.getString("kind")), rs.getString("lock_key"), rs.getString("camera_id"),
                        rs.getString("run_id"), rs.getInt("attempts")))
                .list();
    }

    /** 잠금을 잡은 뒤 다시 읽는다 — 그사이 다른 처리가 끝냈으면 false. */
    boolean stillPending(long id) {
        return jdbc.sql("select exists (select 1 from storage_deletions where id = :id)").param("id", id)
                .query(Boolean.class).single();
    }

    void lock(String lockKey) {
        jdbc.sql("select pg_advisory_xact_lock(hashtextextended(:k, 0))").param("k", lockKey).query((rs, n) -> 1).list();
    }

    void done(long id) {
        jdbc.sql("delete from storage_deletions where id = :id").param("id", id).update();
    }

    /** run 접두어를 지웠으면 그 run 의 key 별 할 일도 끝났다. */
    void doneForRun(String cameraId, String runId) {
        jdbc.sql("delete from storage_deletions where not is_prefix and camera_id = :camera and run_id = :run")
                .param("camera", cameraId).param("run", runId).update();
    }

    void retryAfter(long id, Duration delay) {
        jdbc.sql("""
                        update storage_deletions set attempts = attempts + 1,
                               next_attempt_at = now() + make_interval(secs => :secs)
                        where id = :id
                        """)
                .param("secs", delay.toMillis() / 1000.0).param("id", id).update();
    }

    /** 처리할 수 없는 행(모르는 종류 등)을 실패 횟수는 그대로 두고 뒤로만 미룬다 — 대기열 앞을 막지 않게. */
    void postpone(long id, Duration delay) {
        jdbc.sql("update storage_deletions set next_attempt_at = now() + make_interval(secs => :secs) where id = :id")
                .param("secs", delay.toMillis() / 1000.0).param("id", id).update();
    }

    /**
     * 그 key(또는 그 run)를 가리키는 살아 있는 행이 있는가 — 있으면 지우면 안 된다(삭제를 적은 뒤 재전송으로 되살아남).
     * 잠금을 잡은 뒤에 불러야 한다. 클립은 대표 이벤트의 행(clips)만 본다 — 병합 클립의 연결(clip_event_links)까지 세는 일은
     * 그 key 를 적는 쪽(이벤트 삭제)의 책임이다: 참조가 남아 있으면 애초에 적지 않는다.
     *
     * @throws UnsupportedOperationException 아직 확인 규칙이 없는 종류(SNAPSHOT) — purger 는 지우지 않고 미룬다
     */
    boolean referenced(Pending p) {
        return switch (p.kind()) {
            case SEGMENT -> p.prefix()
                    ? jdbc.sql("select exists (select 1 from recording_segments where camera_id = :camera and run_id = :run)")
                            .param("camera", p.cameraId()).param("run", p.runId()).query(Boolean.class).single()
                    : exists("select exists (select 1 from recording_segments where object_key = :key)", p.objectKey());
            case CLIP -> exists("select exists (select 1 from clips where object_key = :key)", p.objectKey());
            case KEYFRAME -> exists("select exists (select 1 from clips where keyframe_key = :key)", p.objectKey());
            case SNAPSHOT -> throw new UnsupportedOperationException("snapshot deletions are not supported yet");
        };
    }

    private boolean exists(String sql, String key) {
        return jdbc.sql(sql).param("key", key).query(Boolean.class).single();
    }

    public Backlog backlog() {
        return jdbc.sql("""
                        select count(*) as pending,
                               coalesce(extract(epoch from now() - min(enqueued_at)), 0)::bigint as oldest
                        from storage_deletions
                        """)
                .query((rs, n) -> new Backlog(rs.getLong("pending"), rs.getLong("oldest"))).single();
    }
}
