package com.spatialcam.server.profile;

import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;

import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

import com.spatialcam.server.common.ConflictException;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * 이벤트 삭제가 "처음 보는 사람 감지"(UnknownDetected)를 지울 때 unknowns·프로필 쪽에서 할 일(사용자 결정 12-07).
 * 호출자(이벤트 삭제)의 트랜잭션 안에서 돈다. 이벤트 행·클립·검색 벡터는 호출자가 다른 이벤트와 같은 규칙으로 지운다.
 *
 * <p><b>unknowns 행은 지우지 않는다</b> — 사진만 지우기로 표시한다({@code snapshot_status = 'deleted'}, 사람 삭제 V12 와 같은 모양).
 * 그 행의 camera·local_id·감지 시각·profile_id 는 다른 이벤트의 이름 풀이({@link LocalIdResolution}, as-of)의 근거다: 지우면 같은
 * 로컬 id 의 나중 이벤트가 더 예전 감지의 사람으로 잘못 풀린다.
 * 사진과 함께 그 감지의 Re-ID 벡터도 지운다(사용자 결정 12-07 — 처음에는 합쳐진 감지의 벡터를 남겼다).
 * <ul>
 *   <li><b>이름 없는 후보</b>(profile_id 없음): 후보 목록에서 빠지고 등록·합치기 대상이 될 수 없다
 *       ({@link JdbcProfileStore} 의 후보 조회가 거른다). 엣지도 그 로컬 unknown 을 잊도록 기록을 남긴다(V24 unknown_removals —
 *       프로필 동기화가 Remove 로 낸다, {@link JdbcProfileSyncStore}). 안 그러면 엣지는 그 사람을 계속 같은 번호로 흡수해 새 후보가
 *       다시 생기지 않는다. 엣지가 잊은 뒤 그 사람이 다시 보이면 새 번호의 새 후보로 올라온다.</li>
 *   <li><b>사람에 합쳐진 감지</b>: 연결(profile_id)은 그대로 둔다 — 다른 이벤트의 이름 풀이가 본다. 그 사람의 대표 벡터는 남은
 *       감지로 다시 계산하고, 후보 빼기({@link ProfileService#detach})와 같은 방식으로 엣지가 그 사람을 다시 만들게 한다
 *       (새 version + rebuild_version → 동기화의 Remove + Upsert 쌍. 엣지 갤러리는 합친 벡터의 출처를 모른다).
 *       <b>예외</b>: 남은 감지로 엣지가 쓸 수 있는 대표 벡터를 만들 수 없으면(마지막 감지를 지움 등) 그 사람의 저장된 대표 벡터는
 *       그대로 두고 다시 만들지 않는다 — 이벤트 카드 하나를 지웠다고 그 사람이 엣지에서 사라지면 안 되고(proto: 벡터 없는 다시
 *       만들기는 금지), 이 삭제를 막을 이유도 없다. 이때 그 사람에게 남는 벡터는 지운 감지에서 온 것이다. 지우려면 사람을 지운다.
 *       지운 감지에 벡터가 없었으면(기여한 것이 없음) 다시 계산하지 않는다.</li>
 *   <li>그 감지의 사진이 대표 사진이었으면(고른 것이든 자동이든) 남은 감지의 가장 최근 사진으로 바꾸고 고른 표시·원형 영역을
 *       푼다 — 지워질 사진을 가리키는 프로필이 남지 않게.</li>
 * </ul>
 * 사진 오브젝트는 여기서 지우지 않는다. 커밋 뒤 {@link DetectionEraser} 가 지운다('deleted' 인데 snapshot_key 가 남은 행 —
 * 사람 삭제와 같은 길, 실패하면 그 주기 sweep 이 다시). 업로드와 겹치면 올리던 쪽이 'deleted' 를 보고 방금 올린 사진을 지운다
 * (SnapshotMaterializer).
 *
 * <p>잠금 순서: 프로필 행 → unknowns 행(event_id 순). 프로필 변경(합치기·빼기·대표 사진·삭제)과 같은 순서다. 잠그는 사이 그 감지가
 * 다른 사람에 합쳐졌으면 {@link ConflictException}(다시 시도) — 잠그지 않은 프로필의 대표 사진을 건드리지 않는다.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class DetectionRemoval {

    private final JdbcClient jdbc;
    private final ProfileStore store;
    private final ApplicationEventPublisher events;

    /** 그 이벤트들 중 감지(unknowns 행이 있는 것)의 사진·후보 자격을 지운다. 감지가 없으면 아무 일도 하지 않는다. */
    public void forget(String cameraId, Collection<String> eventIds) {
        if (eventIds.isEmpty()) {
            return;
        }
        Set<String> profiles = new TreeSet<>(jdbc.sql("""
                        select distinct profile_id from unknowns
                        where camera_id = :camera and event_id in (:ids) and profile_id is not null
                        """)
                .param("camera", cameraId).param("ids", eventIds).query(String.class).list());
        if (!profiles.isEmpty()) {
            jdbc.sql("select profile_id from profiles where profile_id in (:ids) order by profile_id for update")
                    .param("ids", profiles).query(String.class).list();
        }
        // 엣지도 잊게 할 로컬 unknown(V24): 이름 없는 후보이고, 그 로컬 id 의 가장 최근 감지가 이것일 때만 — 더 나중 감지가 있으면
        // 그 번호는 이미 다른 사람의 것이다(이름 풀이의 as-of 규칙과 같은 순서: 감지 시각, 같으면 event_id). 아직 'deleted' 가 아닌
        // 행만(같은 감지를 두 번 적지 않게). 표시를 바꾸기 전에 읽는다. 엣지의 로컬 unknown id 형식("unknown-…")만 — 기기가 다른
        // 모양(예: 서버 프로필 id "p-…")을 local id 로 보냈어도 그 Remove 로 등록된 사람이 엣지에서 지워지지 않게(검토 12-08).
        record Forget(String eventId, String localId, java.sql.Timestamp detectedAt) {
        }
        List<Forget> forgets = jdbc.sql("""
                        select u.event_id, u.local_id, u.detected_at from unknowns u
                        where u.camera_id = :camera and u.event_id in (:ids) and u.profile_id is null
                          and u.snapshot_status <> 'deleted' and u.local_id like 'unknown-%'
                          and not exists (select 1 from unknowns n
                                          where n.camera_id = u.camera_id and n.local_id = u.local_id
                                            and (n.detected_at, n.event_id) > (u.detected_at, u.event_id))
                        order by u.event_id
                        """)
                .param("camera", cameraId).param("ids", eventIds)
                .query((rs, n) -> new Forget(rs.getString(1), rs.getString(2), rs.getTimestamp(3))).list();
        record Row(String eventId, String profileId, boolean hasVector) {
        }
        List<Row> rows = jdbc.sql("""
                        select event_id, profile_id, embedding is not null as has_vector from unknowns
                        where camera_id = :camera and event_id in (:ids) order by event_id for update
                        """)
                .param("camera", cameraId).param("ids", eventIds)
                .query((rs, n) -> new Row(rs.getString(1), rs.getString(2), rs.getBoolean(3))).list();
        if (rows.isEmpty()) {
            return;
        }
        if (rows.stream().anyMatch(r -> r.profileId() != null && !profiles.contains(r.profileId()))) {
            throw new ConflictException("candidate changed concurrently, retry");
        }
        int marked = jdbc.sql("""
                        update unknowns set snapshot_status = 'deleted', embedding = null,
                               snapshot_key = coalesce(snapshot_key, 'snapshots/' || event_id || '.jpg')
                        where camera_id = :camera and event_id in (:ids)
                        """)
                .param("camera", cameraId).param("ids", eventIds).update();
        Set<String> locked = new java.util.HashSet<>();
        rows.forEach(r -> locked.add(r.eventId()));
        for (Forget f : forgets) {
            if (!locked.contains(f.eventId())) {
                continue;
            }
            jdbc.sql("""
                            insert into unknown_removals (camera_id, version, local_id, event_id, detected_at)
                            values (:camera, :version, :local, :event, :at)
                            """)
                    .param("camera", cameraId).param("version", store.nextVersion(cameraId)).param("local", f.localId())
                    .param("event", f.eventId()).param("at", f.detectedAt()).update();
        }
        for (String profileId : profiles) {
            boolean contributed = rows.stream().anyMatch(r -> profileId.equals(r.profileId()) && r.hasVector());
            store.findProfile(profileId).ifPresent(p -> recompute(p, cameraId, contributed));
        }
        log.info("camera {}: {} detection(s) removed with their events", cameraId, marked);
    }

    /**
     * 감지를 지운 뒤의 그 사람: 대표 사진(ProfileService.snapshotOf 와 같은 규칙 — 고른 것이 남아 있으면 유지, 아니면 가장 최근 사진)과,
     * 지운 감지가 벡터를 보탰으면 대표 벡터. 프로필 행은 호출자가 잠갔다. 잠금 순서는 detach 와 같다(프로필 → 감지 → version 카운터).
     */
    private void recompute(Profile p, String cameraId, boolean contributed) {
        List<UnknownCandidate> linked = store.unknownsOf(p.profileId());   // 지운 감지는 벡터 없음·사진 키 null 로 읽힌다
        String pin = p.snapshotEventId();
        String key = null;
        if (pin != null) {
            key = linked.stream().filter(u -> u.eventId().equals(pin)).map(UnknownCandidate::snapshotKey)
                    .filter(Objects::nonNull).findFirst().orElse(null);
        }
        String keptPin = key == null ? null : pin;
        if (key == null) {
            key = linked.stream().filter(u -> u.snapshotKey() != null)
                    .max((a, b) -> a.detectedAt().compareTo(b.detectedAt())).map(UnknownCandidate::snapshotKey).orElse(null);
        }
        float[] embedding = contributed ? Embeddings.meanDirection(linked) : new float[0];
        if (contributed && Embeddings.usableByEdge(embedding)) {
            long version = store.nextVersion(cameraId);
            store.updateRepresentation(p.profileId(), embedding, key, keptPin, version);   // 사진이 바뀌면 원형 영역도 지워진다
            store.markRebuild(p.profileId(), version);
            log.info("profile {} rebuilt v{} without a deleted detection", p.profileId(), version);
            // kind 는 detached: "합쳐진 감지 하나가 그 사람에서 빠져 대표 벡터가 바뀌었다". 후보 목록에는 돌아오지 않는다
            events.publishEvent(new ProfileChanged(p.profileId(), cameraId, version, ProfileChanged.Kind.DETACHED));
            return;
        }
        if (contributed) {
            // 예외(클래스 설명): 남은 감지로 대표 벡터를 만들 수 없다 — 저장된 대표 벡터를 유지한다
            log.info("profile {} keeps its vector: no usable vector left after a detection was deleted", p.profileId());
        }
        if (Objects.equals(key, p.snapshotKey()) && Objects.equals(keptPin, p.snapshotEventId())) {
            return;
        }
        store.updateSnapshot(p.profileId(), key, keptPin);   // 사진이 바뀌면 원형 영역도 지워진다
        log.info("profile {} representative photo changed (its detection was deleted)", p.profileId());
        events.publishEvent(new ProfileChanged(p.profileId(), cameraId, p.version(), ProfileChanged.Kind.SNAPSHOT));
    }

    /**
     * 보정: 지운 이벤트의 감지 행이 삭제 뒤에 들어온 경우(수신이 이벤트를 저장한 뒤 감지 행을 쓰기 전에 삭제가 끝남) — 이벤트는 없는데
     * 후보로 남는다. 호출자가 그 카메라의 삭제 잠금을 쥐고 읽어, 지울 이벤트의 감지와 <b>한 번의</b> {@link #forget} 으로 처리한다
     * (두 번으로 나누면 첫 번째가 version 카운터를 잡은 뒤 두 번째가 다른 프로필 행을 잠근다 — 프로필 변경의 순서 "프로필 →
     * 카운터" 와 반대).
     *
     * @return 처리할 감지의 event_id
     */
    public List<String> late(String cameraId) {
        return jdbc.sql(LATE.formatted("u.event_id") + " and u.camera_id = :camera")
                .param("camera", cameraId).query(String.class).list();
    }

    /** {@link #late} 가 비어 있지 않은 카메라. 평소에는 비어 있다. */
    public List<String> camerasToSweep() {
        return jdbc.sql(LATE.formatted("distinct u.camera_id")).query(String.class).list();
    }

    /** 지운 기록이 있고 이벤트 행은 없는데 아직 'deleted' 가 아닌 감지 행. %s = 고를 컬럼. */
    private static final String LATE = """
            select %s from unknowns u
            join deleted_events d on d.camera_id = u.camera_id and d.event_id = u.event_id
            where u.snapshot_status <> 'deleted'
              and not exists (select 1 from events e where e.event_id = u.event_id)""";
}
