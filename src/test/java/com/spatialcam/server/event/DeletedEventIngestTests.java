package com.spatialcam.server.event;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

import com.spatialcam.edge.event.v1.EventType;
import com.spatialcam.server.S3TestcontainersConfiguration;
import com.spatialcam.server.TestcontainersConfiguration;
import com.spatialcam.server.clip.ClipRecord;
import com.spatialcam.server.clip.ClipStore;

/**
 * 지운 이벤트의 기록(V23 deleted_events)과 수신: 지운 이벤트·지운 체류의 이벤트는 다시 저장되지 않고, 그 클립도 저장되지 않는다.
 * 다른 이벤트와 같이 쓰는 클립(병합 클립)은 남은 이벤트의 연결만 유지한다. 실제 Postgres. 삭제 자체(기록을 만드는 쪽)는 다음 단계라
 * 여기서는 기록을 직접 넣는다. 스토리지 purger 의 주기 sweep 은 대기열 확인을 방해하지 않게 멀리 미룬다.
 */
@SpringBootTest(properties = {
        "spring.grpc.server.port=0",
        "spatialcam.auth.admin-password=deleted-ingest-admin",
        "spatialcam.auth.jwt-secret=dGVzdC1qd3Qtc2VjcmV0LTAxMjM0NTY3ODlhYmNkZWY=",
        "spatialcam.storage.purge-initial-delay-ms=3600000",
        "spatialcam.event.delete-sweep-initial-delay-ms=3600000"   // 직접 넣은 기록을 보정 sweep 이 건드리지 않게
})
@Import({TestcontainersConfiguration.class, S3TestcontainersConfiguration.class})
class DeletedEventIngestTests {

    static final int LOITERING = EventType.EVENT_TYPE_LOITERING.getNumber();
    static final int TRANSIT = EventType.EVENT_TYPE_TRANSIT.getNumber();

    @Autowired
    JdbcClient jdbc;

    @Autowired
    EventStore events;

    @Autowired
    ClipStore clips;

    private String camera;
    private String other;

    @BeforeEach
    void setUp() {
        camera = "cam-del-" + UUID.randomUUID();
        other = "cam-del-" + UUID.randomUUID();
    }

    @Test
    void deletedEventIsNotStoredAgain() {
        String id = camera + "-1-0";
        assertThat(events.saveIfAbsent(event(id, camera, TRANSIT, null))).isTrue();
        jdbc.sql("delete from events where event_id = ?").param(id).update();
        tombstone(id, camera, null);

        EventRecord resend = event(id, camera, TRANSIT, null);
        assertThat(events.saveIfAbsent(resend)).isFalse();
        assertThat(events.deleted(resend)).isTrue();
        assertThat(exists(id)).isFalse();
        assertThat(count("event_participants", id)).isZero();   // 같은 문장의 대상 행도 들어가지 않는다
    }

    /** 체류는 통째로 지운다 — 삭제 뒤에 처음 오는 그 체류의 이벤트(진행 중이던 체류의 ENDED, event_id 가 새것)도 막는다. */
    @Test
    void lateEventOfADeletedStayIsNotStored() {
        String episode = camera + "-ep1";
        tombstone(camera + "-1-0", camera, episode);   // 지운 STARTED

        EventRecord ended = event(camera + "-1-7", camera, LOITERING,
                "{\"phase\":\"LOITERING_PHASE_ENDED\",\"episode_id\":\"" + episode + "\"}");
        assertThat(events.saveIfAbsent(ended)).isFalse();
        assertThat(events.deleted(ended)).isTrue();

        // 다른 체류·체류가 아닌 이벤트·다른 카메라는 영향이 없다
        assertThat(events.saveIfAbsent(event(camera + "-1-8", camera, LOITERING,
                "{\"episode_id\":\"" + camera + "-ep2\"}"))).isTrue();
        assertThat(events.saveIfAbsent(event(camera + "-1-9", camera, TRANSIT,
                "{\"episode_id\":\"" + episode + "\"}"))).isTrue();       // 체류가 아니면 episode 로 막지 않는다
        assertThat(events.saveIfAbsent(event(other + "-1-0", other, LOITERING,
                "{\"episode_id\":\"" + episode + "\"}"))).isTrue();       // 다른 카메라의 같은 문자열
    }

    /** 지운 체류의 새 event_id 는 그 자체로도 지운 것으로 적힌다 — 그 이벤트의 클립(event_id 로만 식별)이 저장되지 않게. */
    @Test
    void rememberDeletedRecordsTheNewEventIdOfADeletedStay() {
        String episode = camera + "-ep1";
        tombstone(camera + "-1-0", camera, episode);
        String endedId = camera + "-1-7";
        EventRecord ended = event(endedId, camera, LOITERING,
                "{\"phase\":\"LOITERING_PHASE_ENDED\",\"episode_id\":\"" + episode + "\"}");

        events.rememberDeleted(ended);
        events.rememberDeleted(ended);   // 멱등

        assertThat(jdbc.sql("select episode_id from deleted_events where event_id = ? and camera_id = ?")
                .params(endedId, camera).query(String.class).single()).isEqualTo(episode);
        assertThat(jdbc.sql("select vectors_purged_at is not null from deleted_events where event_id = ?").param(endedId)
                .query(Boolean.class).single()).isTrue();   // 벡터는 만들어진 적이 없다
        assertThat(clips.allDeleted(endedId, camera, List.of())).isTrue();
        assertThat(clips.save(clip(endedId, camera, List.of()))).isEqualTo(ClipStore.Saved.DELETED);
    }

    /**
     * 기기가 자기 카메라의 <b>살아 있는</b> 이벤트 id 를 "지운 체류의 이벤트" 모양(type 1 + 지운 episode_id)으로 다시 보내도 그 id 는
     * 지운 것으로 기록되지 않는다 — 기기가 보낸 내용만으로 서버의 이벤트·클립이 지워지는 길이 되지 않게.
     */
    @Test
    void aLiveEventCannotBeTurnedIntoADeletedOneByResendingItAsPartOfADeletedStay() {
        String episode = camera + "-ep1";
        tombstone(camera + "-1-0", camera, episode);
        String live = camera + "-1-5";
        assertThat(events.saveIfAbsent(event(live, camera, TRANSIT, null))).isTrue();

        EventRecord forged = event(live, camera, LOITERING, "{\"episode_id\":\"" + episode + "\"}");
        assertThat(events.saveIfAbsent(forged)).isFalse();
        assertThat(events.deleted(forged)).isTrue();   // gRPC 가 타는 분기
        events.rememberDeleted(forged);

        assertThat(count("deleted_events", live)).isZero();
        assertThat(exists(live)).isTrue();
        assertThat(clips.save(clip(live, camera, List.of()))).isEqualTo(ClipStore.Saved.FIRST);   // 그 클립도 그대로 받는다
    }

    /** episode 없는 체류 이벤트(payload 의 episode_id 가 "")의 기록은 episode 를 비워 둔다 — '' 로 적으면 그런 이벤트가 모두 막힌다. */
    @Test
    void rememberDeletedNeverRecordsAnEmptyEpisode() {
        String id = camera + "-1-0";
        tombstone(id, camera, null);
        EventRecord noEpisode = event(id, camera, LOITERING, "{\"episode_id\":\"\"}");
        jdbc.sql("delete from deleted_events where event_id = ?").param(id).update();
        tombstone(camera + "-1-9", camera, null);

        events.rememberDeleted(noEpisode);

        assertThat(jdbc.sql("select episode_id is null from deleted_events where event_id = ?").param(id)
                .query(Boolean.class).single()).isTrue();
        assertThat(events.saveIfAbsent(event(camera + "-1-3", camera, LOITERING, "{\"episode_id\":\"\"}"))).isTrue();
    }

    /** 기록은 카메라마다 따로다: 다른 카메라가 같은 event_id 문자열을 쓰면 막지 않고, 같은 id 의 기록도 따로 적힌다. */
    @Test
    void tombstoneOfAnotherCameraDoesNotApply() {
        String id = camera + "-1-0";
        tombstone(id, other, null);

        assertThat(events.saveIfAbsent(event(id, camera, TRANSIT, null))).isTrue();
        assertThat(exists(id)).isTrue();
        tombstone(id, camera, null);   // 키가 (camera_id, event_id) — 다른 카메라의 기록과 부딪히지 않는다
        assertThat(count("deleted_events", id)).isEqualTo(2);
    }

    @Test
    void clipOfADeletedEventIsNotStoredAndItsObjectsAreQueuedForDeletion() {
        String id = camera + "-1-0";
        tombstone(id, camera, null);
        ClipRecord clip = clip(id, camera, List.of());

        assertThat(clips.allDeleted(id, camera, List.of())).isTrue();
        assertThat(clips.save(clip)).isEqualTo(ClipStore.Saved.DELETED);

        assertThat(count("clips", id)).isZero();
        assertThat(jdbc.sql("select kind, lock_key from storage_deletions where object_key = ?").param(clip.objectKey())
                .query((rs, n) -> rs.getString(1) + "|" + rs.getString(2)).single())
                .isEqualTo("clip|" + ClipStore.lockKey(camera, id));
        assertThat(jdbc.sql("select kind from storage_deletions where object_key = ?").param(clip.keyframeKey())
                .query(String.class).single()).isEqualTo("keyframe");
    }

    /**
     * 병합 클립(체류가 아닌 이벤트 둘이 한 영상을 같이 쓰는 경우 포함): 연결된 이벤트 하나만 지워졌으면 클립은 그대로 저장되고 남은
     * 이벤트의 연결만 남는다. 대표가 지워져도 연결이 남아 있으면 클립은 저장된다. 전부 지워졌을 때만 저장하지 않는다.
     */
    @Test
    void mergedClipKeepsOnlyTheLinksOfEventsThatWereNotDeleted() {
        String rep = camera + "-1-0";
        String kept = camera + "-1-1";
        String gone = camera + "-1-2";
        tombstone(gone, camera, null);

        assertThat(clips.allDeleted(rep, camera, List.of(kept, gone))).isFalse();
        assertThat(clips.save(clip(rep, camera, List.of(kept, gone)))).isEqualTo(ClipStore.Saved.FIRST);
        assertThat(links(rep)).containsExactly(kept);

        // 대표도 지워졌다 — 남은 연결(kept)이 있으므로 재전송은 여전히 저장된다
        tombstone(rep, camera, null);
        assertThat(clips.allDeleted(rep, camera, List.of(kept, gone))).isFalse();
        assertThat(clips.save(clip(rep, camera, List.of(kept, gone)))).isEqualTo(ClipStore.Saved.AGAIN);
        assertThat(links(rep)).containsExactly(kept);
        assertThat(count("clips", rep)).isEqualTo(1);
        // 영상은 지울 것으로 적히지 않는다. 대표 프레임은 지운 대표의 사진이라 행에서 빠지고 지울 것으로 적힌다(재전송이 되살리지 않는다)
        assertThat(jdbc.sql("select kind from storage_deletions where lock_key = ?").param(ClipStore.lockKey(camera, rep))
                .query(String.class).list()).containsExactly("keyframe");
        assertThat(jdbc.sql("select keyframe_key is null from clips where event_id = ?").param(rep)
                .query(Boolean.class).single()).isTrue();
        assertThat(clips.save(clip(rep, camera, List.of(kept, gone)))).isEqualTo(ClipStore.Saved.AGAIN);   // 또 재전송
        assertThat(jdbc.sql("select keyframe_key is null from clips where event_id = ?").param(rep)
                .query(Boolean.class).single()).isTrue();

        // 마지막 이벤트까지 지워지면 재전송은 저장되지 않는다
        tombstone(kept, camera, null);
        assertThat(clips.allDeleted(rep, camera, List.of(kept, gone))).isTrue();
        assertThat(clips.save(clip(rep, camera, List.of(kept, gone)))).isEqualTo(ClipStore.Saved.DELETED);
    }

    /** 이미 연결돼 있던 이벤트가 나중에 지워지면, 다음 재전송에서 그 연결이 빠진다(되살아나지 않는다). */
    @Test
    void resendDropsTheLinkOfAnEventDeletedSinceTheFirstUpload() {
        String rep = camera + "-1-0";
        String a = camera + "-1-1";
        String b = camera + "-1-2";
        assertThat(clips.save(clip(rep, camera, List.of(a, b)))).isEqualTo(ClipStore.Saved.FIRST);
        assertThat(links(rep)).containsExactly(a, b);

        tombstone(a, camera, null);
        assertThat(clips.save(clip(rep, camera, List.of(a, b)))).isEqualTo(ClipStore.Saved.AGAIN);

        assertThat(links(rep)).containsExactly(b);
    }

    private void tombstone(String eventId, String cameraId, String episodeId) {
        jdbc.sql("insert into deleted_events (event_id, camera_id, episode_id) values (?, ?, ?)")
                .params(eventId, cameraId, episodeId).update();
    }

    private static EventRecord event(String id, String cameraId, int type, String payload) {
        return new EventRecord(id, cameraId, type, 3, 0, null, null, null, null, null, false, payload,
                Instant.parse("2026-12-01T10:00:00Z"), new byte[] {1}, List.of(), List.of(), null);
    }

    private static ClipRecord clip(String eventId, String cameraId, List<String> extra) {
        return new ClipRecord(eventId, cameraId, "clips/" + cameraId + "/" + eventId + ".mp4", "video/mp4", 10,
                null, null, null, null, null, null, false, "keyframes/" + cameraId + "/" + eventId + ".jpg", extra);
    }

    private boolean exists(String eventId) {
        return jdbc.sql("select exists (select 1 from events where event_id = ?)").param(eventId).query(Boolean.class).single();
    }

    private int count(String table, String eventId) {
        return jdbc.sql("select count(*) from " + table + " where event_id = ?").param(eventId).query(Integer.class).single();
    }

    private List<String> links(String clipEventId) {
        return jdbc.sql("select event_id from clip_event_links where clip_event_id = ? order by event_id").param(clipEventId)
                .query(String.class).list();
    }
}
