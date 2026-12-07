package com.spatialcam.server.storage;

import java.time.Duration;
import java.util.List;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import lombok.RequiredArgsConstructor;

/**
 * 오브젝트 스토리지 삭제 대기열(V22 storage_deletions). 행을 지우는 쪽이 <b>같은 트랜잭션에서</b> {@link #enqueue} 로 지울 key 를
 * 적고, 커밋 뒤 {@link StoragePurger} 가 실제로 지운다. 롤백되면 적은 것도 같이 사라진다 — 커밋되지 않은 삭제로 오브젝트가
 * 지워지는 일이 없다.
 */
@Repository
@RequiredArgsConstructor
public class StorageDeletions {

    /** 지우기 직전 살아 있는 행을 확인할 표를 정한다(StoragePurger). */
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
            return null;   // 모르는 종류(더 새 버전이 적은 행) — purger 가 건드리지 않는다
        }
    }

    /**
     * @param prefix  key 가 접두어면 true(그 아래 전부)
     * @param lockKey 지울 때 잡을 advisory lock 문자열, 없으면 null
     */
    public record Pending(long id, String objectKey, boolean prefix, Kind kind, String lockKey, int attempts) {
    }

    private final JdbcClient jdbc;

    /** 호출자의 트랜잭션 안에서. 이미 적힌 key 면 바로 다시 시도하게만 한다(멱등). */
    public void enqueue(Kind kind, String objectKey, boolean prefix, String lockKey) {
        jdbc.sql("""
                        insert into storage_deletions (object_key, is_prefix, kind, lock_key)
                        values (:key, :prefix, :kind, :lock)
                        on conflict (object_key, is_prefix) do update set next_attempt_at = now()
                        """)
                .param("key", objectKey).param("prefix", prefix).param("kind", kind.db())
                .param("lock", lockKey, java.sql.Types.VARCHAR).update();
    }

    /** 지금 시도할 것 — 접두어 먼저(접두어가 지워지면 그 아래 key 는 같이 끝난다), 그다음 오래 기다린 순. */
    List<Pending> due(int limit) {
        return jdbc.sql("""
                        select id, object_key, is_prefix, kind, lock_key, attempts from storage_deletions
                        where next_attempt_at <= now()
                        order by is_prefix desc, next_attempt_at, id limit :limit
                        """)
                .param("limit", limit)
                .query((rs, n) -> new Pending(rs.getLong("id"), rs.getString("object_key"), rs.getBoolean("is_prefix"),
                        Kind.of(rs.getString("kind")), rs.getString("lock_key"), rs.getInt("attempts")))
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

    /** 접두어를 지웠으면 그 아래 key 의 할 일도 끝났다. */
    void doneUnder(String prefix) {
        jdbc.sql("delete from storage_deletions where not is_prefix and starts_with(object_key, :prefix)")
                .param("prefix", prefix).update();
    }

    void retryAfter(long id, Duration delay) {
        jdbc.sql("""
                        update storage_deletions set attempts = attempts + 1,
                               next_attempt_at = now() + make_interval(secs => :secs)
                        where id = :id
                        """)
                .param("secs", delay.toMillis() / 1000.0).param("id", id).update();
    }

    /**
     * 그 key(또는 접두어 아래)를 가리키는 살아 있는 행이 있는가 — 있으면 지우면 안 된다(삭제를 적은 뒤 재전송으로 되살아남).
     * SNAPSHOT 은 아직 쓰는 곳이 없다(이벤트 삭제 단계에서 unknowns·profiles 규칙과 함께 넣는다) — 그때까지는 지우지 않는 쪽으로.
     */
    boolean referenced(Pending p) {
        String sql = switch (p.kind()) {
            case SEGMENT -> p.prefix()
                    ? "select exists (select 1 from recording_segments where starts_with(object_key, :key))"
                    : "select exists (select 1 from recording_segments where object_key = :key)";
            case CLIP -> "select exists (select 1 from clips where object_key = :key)";
            case KEYFRAME -> "select exists (select 1 from clips where keyframe_key = :key)";
            case SNAPSHOT -> throw new IllegalStateException("snapshot deletions are not supported yet");
        };
        return jdbc.sql(sql).param("key", p.objectKey()).query(Boolean.class).single();
    }

    /** 관찰·시험용. */
    public int count() {
        return jdbc.sql("select count(*) from storage_deletions").query(Integer.class).single();
    }
}
