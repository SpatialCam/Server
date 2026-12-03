package com.spatialcam.server.profile;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.client.RestClient;

import com.spatialcam.edge.event.v1.EventType;
import com.spatialcam.server.TestcontainersConfiguration;
import com.spatialcam.server.clip.ClipRecord;
import com.spatialcam.server.clip.ClipStore;
import com.spatialcam.server.event.EventRecord;
import com.spatialcam.server.event.EventStore;
import com.spatialcam.server.unknown.UnknownDetection;
import com.spatialcam.server.unknown.UnknownStore;

/**
 * GET /api/unknowns/{eventId}/frame — 후보의 전체 장면. 실제 Tomcat + Postgres, 이벤트·클립·감지는 수신 경로의 저장 포트로 넣는다
 * (EventFeedTests 와 같은 방식). 링크는 presigned URL 문자열만 본다(로컬 서명).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.grpc.server.port=0",
        "spatialcam.auth.admin-password=frame-test-admin",
        "spatialcam.auth.jwt-secret=dGVzdC1qd3Qtc2VjcmV0LTAxMjM0NTY3ODlhYmNkZWY="
})
@Import(TestcontainersConfiguration.class)
class CandidateFrameTests {

    static final String PASSWORD = "quiet-frame-river";
    static final int FALL = EventType.EVENT_TYPE_FALL.getNumber();
    static final int UNKNOWN = EventType.EVENT_TYPE_UNKNOWN_DETECTED.getNumber();
    static final int TRACK = 4;

    @Value("${local.server.port}")
    int port;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    EventStore events;

    @Autowired
    ClipStore clips;

    @Autowired
    UnknownStore unknowns;

    private RestClient http;
    private String alice;
    private String bob;
    private String cameraA;
    private Instant base;

    @BeforeEach
    void setUp() {
        http = RestClient.builder().baseUrl("http://localhost:" + port)
                .defaultStatusHandler(HttpStatusCode::isError, (req, res) -> { }).build();
        String aliceName = newUser();
        String bobName = newUser();
        alice = login(aliceName);
        bob = login(bobName);
        cameraA = "cam-a-" + UUID.randomUUID();
        own(aliceName, cameraA);
        own(bobName, "cam-b-" + UUID.randomUUID());
        base = Instant.now().truncatedTo(ChronoUnit.MILLIS);
    }

    @Test
    void sameTrackNearestKeyframeWithinTheWindowWins() {
        String candidate = unknownEvent(TRACK, base, "unknown-70");
        String picked = subjectEvent(TRACK, base.minusSeconds(2), null, new int[] {128, 72, 256, 360}, true);
        subjectEvent(TRACK, base.minusMillis(200), null, new int[] {0, 0, 10, 10}, false);  // 더 가깝지만 대표 프레임 없음
        subjectEvent(TRACK + 1, base.minusSeconds(1), null, new int[] {0, 0, 10, 10}, true); // 다른 track
        subjectEvent(TRACK, base.plusSeconds(31), null, new int[] {0, 0, 10, 10}, true);     // 창 밖(재시작 뒤 같은 번호일 수 있음)

        Map<String, Object> body = frame(alice, candidate, 200);
        assertThat(body).containsEntry("sourceEventId", picked).containsEntry("match", "track")
                .containsEntry("offsetSec", -2.0);
        assertThat((String) body.get("keyframeUrl")).contains("keyframes/" + picked + ".jpg").contains("X-Amz-Signature");
        assertThat(body.get("box")).isEqualTo(Map.of("x", 0.1, "y", 0.1, "w", 0.2, "h", 0.5));   // 1280x720 기준 0–1
    }

    /**
     * S6: offsetSec = 대표 프레임 사진 시각 − 후보 사진 시각, 둘 다 판정 시각(judged_wall_ms). 고르는 순서는 wall_time 그대로.
     * 앞당긴 발생 시각끼리의 차(−2 s)가 아니라 실제 두 사진 사이(판정 1.5 s − 후보 사진 4 s = −2.5 s).
     */
    @Test
    void offsetIsBetweenTheJudgedPhotoTimes() {
        String candidate = unknownEvent(TRACK, base, "unknown-79");
        judged(candidate, base.plusSeconds(4));                                 // 얼굴 대기 뒤 사진(판정 = 사진 시각)
        String picked = subjectEvent(TRACK, base.minusSeconds(2), null, new int[] {128, 72, 256, 360}, true);
        judged(picked, base.plusMillis(1_500));                                 // 발생은 앞당겨짐, 대표 프레임은 판정 프레임

        assertThat(frame(alice, candidate, 200)).containsEntry("sourceEventId", picked).containsEntry("offsetSec", -2.5);
    }

    /** 판정 시각이 없는 쪽(구 엣지)은 그쪽만 발생 시각으로 후퇴한다. */
    @Test
    void aMissingJudgedTimeFallsBackPerSide() {
        String candidate = unknownEvent(TRACK, base, "unknown-80");             // 구 엣지 후보 → detected_at
        String picked = subjectEvent(TRACK, base.minusSeconds(2), null, null, true);
        judged(picked, base.plusMillis(1_500));
        assertThat(frame(alice, candidate, 200)).containsEntry("offsetSec", 1.5);

        String newCandidate = unknownEvent(TRACK + 7, base, "unknown-81");
        judged(newCandidate, base.plusSeconds(3));
        subjectEvent(TRACK + 7, base.minusSeconds(1), null, null, true);        // 구 엣지 소스 → wall_time
        assertThat(frame(alice, newCandidate, 200)).containsEntry("offsetSec", -4.0);
    }

    @Test
    void companionRowOfTheSameTrackCountsToo() {
        String candidate = unknownEvent(TRACK, base, "unknown-71");
        subjectEvent(TRACK, base.minusSeconds(5), null, null, true);
        String id = "test-" + UUID.randomUUID();
        events.saveIfAbsent(new EventRecord(id, cameraA, FALL, 9, 0, new int[] {0, 0, 50, 50}, 1280, 720, null, null,
                false, null, base.plusSeconds(1), new byte[] {1},
                List.of(new EventRecord.Participant(TRACK, 0, new int[] {640, 360, 320, 180}, null, false))));
        keyframe(id);

        Map<String, Object> body = frame(alice, candidate, 200);
        assertThat(body).containsEntry("sourceEventId", id).containsEntry("offsetSec", 1.0);
        assertThat(body.get("box")).isEqualTo(Map.of("x", 0.5, "y", 0.5, "w", 0.25, "h", 0.25));   // 동반 행의 box
    }

    @Test
    void sameTrackRowsCarryingAnotherPersonIdAreSkipped() {
        // 엣지가 재시작하면 track 번호가 다시 붙는다 — 창 안이라도 다른 사람 id 가 실린 행은 남의 장면이다
        String candidate = unknownEvent(TRACK, base, "unknown-76");
        subjectEvent(TRACK, base.minusMillis(500), "unknown-99", null, true);              // 가장 가깝지만 다른 사람
        subjectEvent(TRACK, base.plusMillis(700), "p-" + UUID.randomUUID(), null, true);   // 등록된 다른 사람(서버 id)
        String same = subjectEvent(TRACK, base.minusSeconds(3), "unknown-76", null, true); // 같은 로컬 id
        Map<String, Object> body = frame(alice, candidate, 200);
        assertThat(body).containsEntry("sourceEventId", same).containsEntry("match", "track");

        String lonely = unknownEvent(TRACK + 2, base, "unknown-77");
        subjectEvent(TRACK + 2, base.plusSeconds(1), "unknown-98", null, true);            // 다른 사람만 있음
        frame(alice, lonely, 404);
    }

    @Test
    void fallsBackToEventsTheLocalIdResolvesToThisDetection() {
        String candidate = unknownEvent(TRACK, base, "unknown-72");
        String later = subjectEvent(9, base.plusSeconds(60), "unknown-72", null, true);   // track 창 밖, 로컬 id 일치

        Map<String, Object> body = frame(alice, candidate, 200);
        assertThat(body).containsEntry("sourceEventId", later).containsEntry("match", "local-id")
                .containsEntry("box", null);                                              // box 없음 → null
    }

    @Test
    void localIdEventsAfterTheNumberIsReusedAreSomeoneElse() {
        String candidate = unknownEvent(TRACK, base, "unknown-73");
        unknownEvent(11, base.plusSeconds(100), "unknown-73");                           // 엣지 재시작 뒤 같은 번호: 새 사람
        subjectEvent(12, base.plusSeconds(120), "unknown-73", null, true);

        frame(alice, candidate, 404);
    }

    @Test
    void notMineMissingOrWithoutKeyframeIs404() {
        String candidate = unknownEvent(TRACK, base, "unknown-74");
        subjectEvent(TRACK, base.minusSeconds(1), null, null, false);                    // 같은 track 이지만 대표 프레임 없음
        frame(alice, candidate, 404);

        subjectEvent(TRACK, base.minusSeconds(2), null, null, true);
        frame(alice, candidate, 200);
        frame(bob, candidate, 404);                                                       // 남의 후보 — 있는지도 알려 주지 않는다
        frame(alice, "test-" + UUID.randomUUID(), 404);
        frame(alice, "x".repeat(129), 404);
    }

    @Test
    void erasedCandidateIs404AfterTheProfileIsDeleted() {
        String candidate = unknownEvent(TRACK, base, "unknown-75");
        subjectEvent(TRACK, base.minusSeconds(1), null, null, true);
        String profile = register(candidate);
        frame(alice, candidate, 200);                                                     // 이름이 붙은 뒤에도 열린다

        assertThat(http.delete().uri("/api/profiles/" + profile).header(HttpHeaders.AUTHORIZATION, "Bearer " + alice)
                .retrieve().toBodilessEntity().getStatusCode().value()).isEqualTo(204);
        frame(alice, candidate, 404);                                                     // 얼굴 데이터 삭제 = 팝업도 닫힌다
    }

    @Test
    void normalizedBoxClampsAndRejectsUnknownFrames() {
        assertThat(CandidateFrameService.normalized(new int[] {-10, 0, 20, 10}, 100, 100))
                .isEqualTo(new CandidateFrameService.Box(0, 0, 0.1, 0.1));
        assertThat(CandidateFrameService.normalized(new int[] {90, 90, 50, 50}, 100, 100))
                .isEqualTo(new CandidateFrameService.Box(0.9, 0.9, 0.1, 0.1));
        assertThat(CandidateFrameService.normalized(new int[] {0, 0, 10, 10}, 0, 100)).isNull();
        assertThat(CandidateFrameService.normalized(null, 100, 100)).isNull();
        assertThat(CandidateFrameService.normalized(new int[] {200, 0, 10, 10}, 100, 100)).isNull();   // 프레임 밖
    }

    /**
     * 사용자 격리(12-03): 같은 event_id 의 클립 행이 다른 카메라 것이면(다른 기기가 남의 id 로 올림 — 수신 경로가 막지만 이미 있던 행·
     * 경쟁 대비) 그 대표 프레임은 후보 팝업에 쓰지 않는다.
     */
    @Test
    void aKeyframeRowFromAnotherCameraIsNeverPicked() {
        String candidate = unknownEvent(TRACK, base, "unknown-72");
        String source = subjectEvent(TRACK, base.minusSeconds(1), null, new int[] {128, 72, 256, 360}, false);
        jdbc.sql("update clips set camera_id = 'cam-intruder', keyframe_key = 'keyframes/cam-intruder/x.jpg'"
                + " where event_id = :id").param("id", source).update();

        frame(alice, candidate, 404);
    }

    // ---------------------------------------------------------------- helpers

    /** UnknownDetected 이벤트 + 감지 행 (수신 경로가 남기는 것). */
    private String unknownEvent(int track, Instant at, String localId) {
        String id = "test-" + UUID.randomUUID();
        assertThat(events.saveIfAbsent(new EventRecord(id, cameraA, UNKNOWN, track, 0, null, 1280, 720, null, localId,
                false, null, at, new byte[] {1}, List.of()))).isTrue();
        float[] embedding = new float[512];
        embedding[0] = 1f;
        unknowns.insertIfAbsent(new UnknownDetection(id, cameraA, localId, at, embedding, -1f, null));
        return id;
    }

    private String subjectEvent(int track, Instant at, String localId, int[] box, boolean withKeyframe) {
        String id = "test-" + UUID.randomUUID();
        assertThat(events.saveIfAbsent(new EventRecord(id, cameraA, FALL, track, 0, box, 1280, 720, null, localId,
                false, null, at, new byte[] {1}, List.of()))).isTrue();
        if (withKeyframe) {
            keyframe(id);
        } else {
            clips.upsert(new ClipRecord(id, cameraA, "clips/" + id + ".mp4", "video/mp4", 1234,
                    at.minusSeconds(5), at.plusSeconds(5), at, 640, 360, 15, false, null));
        }
        return id;
    }

    /** 수신 경로가 EventDTO.judged_wall_ms 로 남기는 값(EventMapper 는 EdgeEventGrpcServiceTests 가 본다). */
    private void judged(String eventId, Instant at) {
        jdbc.sql("update events set judged_wall_ms = :ms where event_id = :id")
                .param("ms", at.toEpochMilli()).param("id", eventId).update();
    }

    private void keyframe(String eventId) {
        clips.upsert(new ClipRecord(eventId, cameraA, "clips/" + eventId + ".mp4", "video/mp4", 1234,
                base.minusSeconds(5), base.plusSeconds(5), base, 640, 360, 15, false, "keyframes/" + eventId + ".jpg"));
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> frame(String token, String eventId, int expected) {
        ResponseEntity<Map> res = http.get().uri("/api/unknowns/{id}/frame", eventId)
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + token).retrieve().toEntity(Map.class);
        assertThat(res.getStatusCode().value()).as("frame %s", res.getBody()).isEqualTo(expected);
        return res.getBody();
    }

    private String register(String unknownEventId) {
        ResponseEntity<Map> res = http.post().uri("/api/profiles")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + alice).contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("name", "엄마", "unknownEventIds", List.of(unknownEventId))).retrieve().toEntity(Map.class);
        assertThat(res.getStatusCode().value()).as("register %s", res.getBody()).isEqualTo(201);
        return (String) res.getBody().get("profileId");
    }

    private String newUser() {
        String name = "u" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        assertThat(http.post().uri("/api/auth/signup").contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("username", name, "password", PASSWORD, "privacyConsent", true))
                .retrieve().toBodilessEntity().getStatusCode().value()).isEqualTo(201);
        return name;
    }

    private String login(String username) {
        ResponseEntity<Map> res = http.post().uri("/api/auth/login").contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("username", username, "password", PASSWORD)).retrieve().toEntity(Map.class);
        assertThat(res.getStatusCode().value()).as("login " + username).isEqualTo(200);
        return (String) res.getBody().get("access_token");
    }

    private void own(String username, String cameraId) {
        jdbc.sql("""
                        insert into cameras (camera_id, secret_hash, owner_id, claimed_at)
                        values (:camera, '{noop}unused', (select id from users where username = :user), now())
                        """)
                .param("camera", cameraId).param("user", username).update();
    }
}
