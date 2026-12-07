package com.spatialcam.server.event;

import java.sql.Types;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.spatialcam.edge.event.v1.EventType;
import com.spatialcam.server.clip.ClipStore;
import com.spatialcam.server.common.ConflictException;
import com.spatialcam.server.common.NotFoundException;
import com.spatialcam.server.profile.DetectionRemoval;
import com.spatialcam.server.storage.StorageDeletions;
import com.spatialcam.server.storage.StoragePurger;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * 이벤트 삭제(사용자 결정 12-07). 한 트랜잭션에서: 지운 기록(V23 deleted_events) → 클립 정리 → events 행 삭제(대상·가구 위치·설명
 * 수정·색인 장부는 FK cascade). 오브젝트는 여기서 지우지 않고 삭제 대기열(V22)에 적는다 — 커밋 뒤 {@link StoragePurger} 가 지운다.
 * S3·Qdrant 호출은 트랜잭션 안에 없다.
 *
 * <h2>무엇이 같이 지워지나</h2>
 * <ul>
 *   <li>체류(LOITERING) 이벤트: 같은 카메라·같은 episode_id 의 이벤트 전부(시작·종료)와, 그 체류의 시작 카드로 접혀 있던 도착
 *       (Transit SETTLED — 다른 체류 카드로도 접힐 수 있으면 남긴다). 체류를 반만 지우면 남은 쪽이 영상 구간을 잃는다.</li>
 *   <li>그 밖(쓰러짐·이동): 그 이벤트 하나.</li>
 *   <li>처음 보는 사람 감지(UNKNOWN_DETECTED): 그 이벤트 하나 + 그 감지의 얼굴 사진·Re-ID 벡터. 후보·프로필 쪽 처리는
 *       {@link DetectionRemoval}(후보 목록에서 빠짐, 합쳐진 사람의 대표 벡터·사진을 남은 감지로 다시).</li>
 * </ul>
 *
 * <h2>다른 이벤트의 영상은 지우지 않는다</h2>
 * <ul>
 *   <li><b>클립</b>(V17: 한 영상을 여러 이벤트가 같이 쓴다 — 대표 1 + 연결 n): clips 행과 오브젝트는 <b>대표가 지워졌고, 남은 연결 행이
 *       하나도 없을 때만</b> 지운다. 연결 행은 지운 이벤트의 것만 뺀다. events 표로 세지 않는다 — 클립이 메타보다 먼저 오는 순서가
 *       허용되므로, 아직 events 행이 없는 연결 이벤트도 그 영상의 주인이다. 대표만 지워지고 연결이 남으면 행은 남고(남은 이벤트가
 *       그 영상을 본다) 대표 프레임만 지운다(지운 이벤트의 판정 사진). 수신({@code ClipStore.save})이 같은 규칙을 쓴다.</li>
 *   <li><b>연속 녹화 조각</b>: 여기서 건드리지 않는다. 조각은 체류에 딸린 것이 아니라 시간대에 딸려 있고, 어느 체류도 쓰지 않게 된
 *       조각만 SegmentGc 가 지운다(이벤트가 남은 체류가 하나라도 그 조각을 쓰면 남는다).</li>
 * </ul>
 *
 * <h2>잠금</h2>
 * 카메라 단위 잠금(삭제·보정끼리 직렬화) → 관련 클립의 잠금({@link ClipStore#lockKey}, 수신·purger 와 같은 것). 클립 잠금은 지울 이벤트
 * 자신의 것(행이 없어도 — 첫 수신과 겹칠 수 있다)과, 그 이벤트가 연결된 클립의 대표 것. 잠근 뒤 연결을 다시 읽어 새 대표가 보이면 그것도
 * 잠근다. 클립 잠금을 여러 개 잡는 것은 카메라 잠금을 쥔 쪽뿐이고 수신·purger 는 하나만 잡으므로 교착이 없다.
 *
 * <h2>삭제와 겹친 수신</h2>
 * 이벤트 저장 문장은 잠금 없이 지운 기록을 확인하므로, 삭제가 커밋되기 전에 시작한 저장(같은 id 의 재전송, 지운 체류의 늦은 종료)은
 * 들어갈 수 있다. 창이 "삭제 문장 ~ 커밋" 전체라 커밋 직후 한 번 보는 것으로는 닫히지 않는다 → {@link #sweep} 이 주기적으로
 * "지운 기록이 있는데 남아 있는 이벤트·클립·연결" 을 찾아 같은 삭제를 다시 한다. 기록은 영구라 언제든 찾을 수 있다.
 *
 * <h2>보정이 지울 수 있는 범위(기기를 믿지 않는다)</h2>
 * 보정의 근거는 지운 기록뿐이고, 기록의 두 값은 이렇게만 생긴다.
 * <ul>
 *   <li><b>episode_id</b>("이 체류의 이벤트를 모두 지운다"): 사용자의 삭제가, 그때 서버에 저장돼 있던 행에서 읽어 적는다. 한 번 적힌
 *       기록의 episode_id 는 바꾸지 않는다 — 보정이 다시 들어온 행(기기가 보낸 값)으로 덮어쓰면, 기기가 살아 있는 체류의 episode 를
 *       실어 보내 그 체류 전체를 지우게 할 수 있다(검토 12-07 M1).</li>
 *   <li><b>event_id</b>: 사용자의 삭제, 그리고 수신이 "지운 체류의 이벤트" 로 막은 새 id({@code EventStore.rememberDeleted} — events 행이
 *       없을 때만). 뒤쪽은 동시에 보낸 두 요청으로 기기가 <b>방금 자기가 보낸 이벤트 하나</b>에 기록을 만들 수 있다(저장 문장은
 *       커밋 전의 다른 저장을 보지 못한다). 그 이벤트 하나가 보정으로 지워질 뿐, 다른 이벤트로 번지지 않는다 — 번지는 길은
 *       episode_id 뿐이고 그것은 위 규칙으로 막혀 있다.</li>
 * </ul>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class EventDeletionService {

    private static final int UNKNOWN_DETECTED = EventType.EVENT_TYPE_UNKNOWN_DETECTED_VALUE;
    private static final int LOITERING = EventType.EVENT_TYPE_LOITERING_VALUE;

    private final JdbcClient jdbc;
    private final TransactionTemplate tx;
    private final StorageDeletions deletions;
    private final StoragePurger purger;
    private final ApplicationEventPublisher events;
    private final DetectionRemoval detections;

    private record Target(String cameraId, int type, String episodeId) {
    }

    /**
     * @return 이번에 지워진 이벤트 id(이미 지워져 있었으면 빈 목록 — 멱등)
     * @throws NotFoundException 없는 이벤트이거나 내 카메라의 것이 아니다(구분하지 않는다)
     * @throws ConflictException 지우는 사이 그 감지가 다른 사람에 합쳐졌다(다시 시도)
     */
    public List<String> delete(long ownerId, String eventId) {
        List<String> deleted = tx.execute(status -> deleteOwned(ownerId, eventId));
        if (!deleted.isEmpty()) {
            log.info("user {} deleted event {} ({} event(s) in all)", ownerId, eventId, deleted.size());
        }
        return deleted;
    }

    private List<String> deleteOwned(long ownerId, String eventId) {
        Target t = jdbc.sql("""
                        select e.camera_id, e.type, nullif(e.payload ->> 'episode_id', '') as episode_id
                        from events e join cameras c on c.camera_id = e.camera_id
                        where e.event_id = :id and c.owner_id = :owner
                        """)
                .param("id", eventId).param("owner", ownerId)
                .query((rs, n) -> new Target(rs.getString("camera_id"), rs.getInt("type"), rs.getString("episode_id")))
                .optional().orElse(null);
        if (t == null) {
            boolean alreadyDeleted = jdbc.sql("""
                            select exists (select 1 from deleted_events d join cameras c on c.camera_id = d.camera_id
                                           where d.event_id = :id and c.owner_id = :owner)
                            """)
                    .param("id", eventId).param("owner", ownerId).query(Boolean.class).single();
            if (!alreadyDeleted) {
                throw new NotFoundException("event not found");
            }
            return List.of();
        }
        lockCamera(t.cameraId());
        // 잠금 뒤에 대상을 읽는다 — 같은 체류를 지우는 다른 요청이 먼저 끝냈으면 비어 있다
        Set<String> ids = expand(t, eventId);
        return ids.isEmpty() ? List.of() : remove(t.cameraId(), ids, ownerId);
    }

    /** 같이 지울 이벤트: 같은 체류의 이벤트 전부 + 그 체류 카드로만 접히는 도착. */
    private Set<String> expand(Target t, String eventId) {
        boolean stay = t.type() == LOITERING && t.episodeId() != null;
        Set<String> ids = new TreeSet<>(jdbc.sql("""
                        select e.event_id from events e
                        where e.camera_id = :camera
                          and (e.event_id = :id
                               or (cast(:stay as boolean) and e.type = 1 and e.payload ->> 'episode_id' = :episode))
                        """)
                .param("camera", t.cameraId()).param("id", eventId).param("stay", stay)
                .param("episode", t.episodeId(), Types.VARCHAR).query(String.class).list());
        if (ids.isEmpty() || t.type() != LOITERING) {
            return ids;
        }
        ids.addAll(jdbc.sql("""
                        select s.event_id from events s join events f on %s
                        where f.camera_id = :camera and f.event_id in (:ids)
                          and not exists (select 1 from events o where %s and o.event_id not in (:ids))
                        """.formatted(EventFolds.pair("s", "f"), EventFolds.pair("s", "o")))
                .param("camera", t.cameraId()).param("ids", ids).query(String.class).list());
        return ids;
    }

    /** 카메라 잠금을 쥔 채 부른다. */
    private List<String> remove(String cameraId, Set<String> ids, Long deletedBy) {
        return remove(cameraId, ids, deletedBy, List.of());
    }

    /** @param lateDetections 이벤트는 이미 없는데 감지 행만 남은 것(보정) — 지울 이벤트의 감지와 한 번에 처리한다 */
    private List<String> remove(String cameraId, Set<String> ids, Long deletedBy, List<String> lateDetections) {
        Set<String> reps = lockClipsOf(cameraId, ids);
        // 감지(UNKNOWN_DETECTED)의 사진·벡터·후보 자격 — 프로필 행 → unknowns 행 → version 카운터 순으로 한 번에 잠근다
        Set<String> detectionIds = new TreeSet<>(ids);
        detectionIds.addAll(lateDetections);
        detections.forget(cameraId, detectionIds);
        // 지운 기록. episode_id 는 빈 문자열로 적지 않는다(nullif) — '' 로 적으면 episode 없는 모든 체류 이벤트가 막힌다.
        // 이미 기록이 있던 id(재전송이 삭제와 겹쳐 다시 들어온 것)는 벡터 정리를 다시 하게 vectors_purged_at 을 비운다.
        // 그때 episode_id 는 <바꾸지 않는다>: 다시 들어온 행의 값은 기기가 보낸 것이다(클래스 설명 "보정이 지울 수 있는 범위").
        int recorded = jdbc.sql("""
                        insert into deleted_events (event_id, camera_id, episode_id, deleted_by)
                        select e.event_id, e.camera_id,
                               case when e.type = 1 then nullif(e.payload ->> 'episode_id', '') end, :by
                        from events e where e.camera_id = :camera and e.event_id in (:ids)
                        on conflict (camera_id, event_id) do update set
                            vectors_purged_at = null,
                            deleted_by = coalesce(excluded.deleted_by, deleted_events.deleted_by)
                        """)
                .param("by", deletedBy, Types.BIGINT).param("camera", cameraId).param("ids", ids).update();
        if (recorded != ids.size()) {
            // 카메라 잠금을 쥐고 방금 읽은 행들이다 — 수가 다르면 전제가 깨진 것. 기록 없이 지우지 않는다(롤백)
            throw new IllegalStateException("recorded " + recorded + " of " + ids.size() + " deletion(s)");
        }
        cleanClips(cameraId, reps);
        jdbc.sql("delete from events where camera_id = :camera and event_id in (:ids)")
                .param("camera", cameraId).param("ids", ids).update();
        events.publishEvent(new EventsDeleted(cameraId, List.copyOf(ids)));
        kickPurgerAfterCommit();
        return List.copyOf(ids);
    }

    /**
     * 지울 이벤트와 관련된 클립(대표 id)을 모두 잠그고 그 대표들을 돌려준다: 이벤트 자신의 클립(대표 = 자기 id, 행이 없어도 잠근다)과
     * 그 이벤트가 연결된 클립. 잠근 뒤 연결을 다시 읽는다 — 잠그는 사이 수신이 새 연결을 썼을 수 있다.
     */
    private Set<String> lockClipsOf(String cameraId, Set<String> ids) {
        Set<String> held = new TreeSet<>();
        while (true) {
            Set<String> reps = new TreeSet<>(ids);
            reps.addAll(jdbc.sql("select clip_event_id from clip_event_links where camera_id = :camera and event_id in (:ids)")
                    .param("camera", cameraId).param("ids", ids).query(String.class).list());
            List<String> need = reps.stream().filter(r -> !held.contains(r)).toList();   // TreeSet — 정렬 순
            if (need.isEmpty()) {
                return reps;
            }
            lockClips(cameraId, need);
            held.addAll(need);
        }
    }

    private void lockClips(String cameraId, Iterable<String> reps) {
        for (String rep : reps) {
            lock(ClipStore.lockKey(cameraId, rep));
        }
    }

    /**
     * 클립 정리(그 클립들의 잠금을 쥔 채). 규칙은 수신과 같다:
     * 지운 이벤트의 연결 행을 뺀다 → 대표가 지워졌고 남은 연결이 없으면 행을 지우고 영상·대표 프레임을 대기열에 →
     * 대표가 지워졌는데 연결이 남았으면 행은 두고 대표 프레임만 지운다 → 대표가 살아 있으면 그대로.
     * (대기열에 적는 조건은 {@link StorageDeletions} 클래스 설명의 조건과 같아야 한다.)
     */
    private void cleanClips(String cameraId, Set<String> reps) {
        if (reps.isEmpty()) {
            return;
        }
        jdbc.sql("""
                        delete from clip_event_links l using deleted_events d
                        where l.camera_id = :camera and l.clip_event_id in (:reps)
                          and d.event_id = l.event_id and d.camera_id = l.camera_id
                        """)
                .param("camera", cameraId).param("reps", reps).update();
        List<String> goneReps = jdbc.sql("select event_id from deleted_events where camera_id = :camera and event_id in (:reps)")
                .param("camera", cameraId).param("reps", reps).query(String.class).list();
        for (String rep : goneReps) {
            String lock = ClipStore.lockKey(cameraId, rep);
            boolean linked = jdbc.sql(
                            "select exists (select 1 from clip_event_links where clip_event_id = :rep and camera_id = :camera)")
                    .param("rep", rep).param("camera", cameraId).query(Boolean.class).single();
            if (!linked) {
                jdbc.sql("delete from clips where event_id = :rep and camera_id = :camera returning object_key, keyframe_key")
                        .param("rep", rep).param("camera", cameraId)
                        .query((rs, n) -> new String[] {rs.getString(1), rs.getString(2)}).list()
                        .forEach(keys -> {
                            deletions.enqueue(StorageDeletions.Kind.CLIP, keys[0], lock);
                            if (keys[1] != null) {
                                deletions.enqueue(StorageDeletions.Kind.KEYFRAME, keys[1], lock);
                            }
                        });
            } else {
                List<String> frames = jdbc.sql("""
                                select keyframe_key from clips
                                where event_id = :rep and camera_id = :camera and keyframe_key is not null
                                """)
                        .param("rep", rep).param("camera", cameraId).query(String.class).list();
                if (!frames.isEmpty()) {
                    jdbc.sql("update clips set keyframe_key = null where event_id = :rep and camera_id = :camera")
                            .param("rep", rep).param("camera", cameraId).update();
                    frames.forEach(frame -> deletions.enqueue(StorageDeletions.Kind.KEYFRAME, frame, lock));
                }
            }
        }
    }

    /** 기동 뒤 + 주기: 삭제와 겹친 수신이 남긴 것을 지운다. */
    @Scheduled(initialDelayString = "${spatialcam.event.delete-sweep-initial-delay-ms:60000}",
            fixedDelayString = "${spatialcam.event.delete-sweep-interval-ms:60000}")
    void sweepQuietly() {
        try {
            sweep();
        } catch (RuntimeException e) {
            log.warn("deleted-event sweep failed: {}", e.getClass().getSimpleName());
        }
    }

    /**
     * 지운 기록이 있는데 남아 있는 것을 지운다: (1) 이벤트 — 같은 id 의 재전송, 지운 체류의 이벤트 (2) 대표가 지워졌는데 남은 클립
     * 행·대표 프레임, 지운 이벤트의 연결 행(메타보다 먼저 온 클립, 잠금 없이 생긴 기록) (3) 삭제 뒤에 들어온 감지 행
     * ({@link DetectionRemoval#late}). 평소에는 세 조회 모두 비어 있다.
     *
     * @return 이번에 지운 이벤트 수
     */
    public int sweep() {
        Map<String, Set<String>> strayEvents = byCamera(STRAY_EVENTS.formatted(""));
        Map<String, Set<String>> strayClips = byCamera(STRAY_CLIPS);
        Set<String> cameras = new TreeSet<>(strayEvents.keySet());
        cameras.addAll(strayClips.keySet());
        cameras.addAll(detections.camerasToSweep());
        int removed = 0;
        for (String camera : cameras) {
            try {
                removed += tx.execute(status -> sweepCamera(camera));
            } catch (RuntimeException e) {
                // 한 카메라의 실패가 뒤 카메라의 보정을 막지 않게 — 그 카메라는 다음 주기에 다시 시도한다
                log.warn("deleted-event sweep failed for camera {}: {}", camera, e.toString());
            }
        }
        if (removed > 0) {
            log.info("deleted-event sweep removed {} event(s) that were stored while their deletion was committing", removed);
        }
        return removed;
    }

    private int sweepCamera(String camera) {
        lockCamera(camera);
        // 잠금 뒤 다시 읽는다(그 사이 삭제·다른 인스턴스의 보정이 끝냈을 수 있다)
        Set<String> ids = new TreeSet<>(jdbc.sql(STRAY_EVENTS.formatted("and e.camera_id = :camera"))
                .param("camera", camera).query((rs, n) -> rs.getString(2)).list());
        Set<String> reps = new TreeSet<>(jdbc.sql("select * from (" + STRAY_CLIPS + ") s where s.camera_id = :camera")
                .param("camera", camera).query((rs, i) -> rs.getString(2)).list());
        // 쓰기 전에 잠근다: 정리할 클립의 잠금 → (remove 안에서) 지울 이벤트 쪽 클립의 잠금 → 그 뒤에 쓴다
        lockClips(camera, reps);
        List<String> late = detections.late(camera);   // 삭제 뒤에 들어온 감지 행
        int n = 0;
        if (!ids.isEmpty()) {
            n = remove(camera, ids, null, late).size();
        } else if (!late.isEmpty()) {
            detections.forget(camera, late);
        }
        if (!reps.isEmpty()) {
            cleanClips(camera, reps);
            kickPurgerAfterCommit();
        }
        if (!late.isEmpty()) {
            // 사진 정리를 깨우고, 화면(후보 목록)에서 그 id 를 빼게 한다
            events.publishEvent(new EventsDeleted(camera, late));
        }
        return n;
    }

    /**
     * 지운 기록에 걸리는데 남아 있는 이벤트. 두 조건을 OR 로 한 조인에 넣지 않고 UNION 으로 나눈다 —
     * 각각 인덱스를 탈 수 있게(기록의 키 / deleted_events_episode_idx). %s = 카메라 조건(양쪽에 같은 것).
     */
    private static final String STRAY_EVENTS = """
            select e.camera_id, e.event_id from events e
            join deleted_events d on d.camera_id = e.camera_id and d.event_id = e.event_id
            where true %1$s
            union
            select e.camera_id, e.event_id from events e
            join deleted_events d on d.camera_id = e.camera_id and d.episode_id = e.payload ->> 'episode_id'
            where e.type = 1 and d.episode_id is not null %1$s""";

    /** 정리할 클립(대표 id): 대표가 지워졌는데 대표 프레임이 남았거나 살아 있는 연결이 없는 행, 지운 이벤트의 연결이 붙은 클립. */
    private static final String STRAY_CLIPS = """
            select c.camera_id, c.event_id from clips c
            join deleted_events d on d.event_id = c.event_id and d.camera_id = c.camera_id
            where c.keyframe_key is not null
               or not exists (select 1 from clip_event_links l where l.clip_event_id = c.event_id
                              and not exists (select 1 from deleted_events x
                                              where x.event_id = l.event_id and x.camera_id = l.camera_id))
            union
            select l.camera_id, l.clip_event_id from clip_event_links l
            join deleted_events d on d.event_id = l.event_id and d.camera_id = l.camera_id""";

    private Map<String, Set<String>> byCamera(String sql) {
        Map<String, Set<String>> out = new LinkedHashMap<>();
        for (String[] row : jdbc.sql(sql).query((rs, n) -> new String[] {rs.getString(1), rs.getString(2)}).list()) {
            out.computeIfAbsent(row[0], k -> new TreeSet<>()).add(row[1]);
        }
        return out;
    }

    private void lockCamera(String cameraId) {
        lock("event-delete:" + cameraId);
    }

    private void lock(String key) {
        jdbc.sql("select pg_advisory_xact_lock(hashtextextended(:k, 0))").param("k", key).query((rs, n) -> 1).list();
    }

    /** 대기열에 적은 것을 커밋 뒤 바로 지우게 깨운다(안 깨워도 주기 sweep 이 지운다). */
    private void kickPurgerAfterCommit() {
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                purger.kick();
            }
        });
    }
}
