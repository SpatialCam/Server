package com.spatialcam.server.profile;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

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

import com.spatialcam.server.S3TestcontainersConfiguration;
import com.spatialcam.server.TestcontainersConfiguration;
import com.spatialcam.server.storage.ObjectStorage;
import com.spatialcam.server.unknown.UnknownDetection;
import com.spatialcam.server.unknown.UnknownStore;

/**
 * 프로필 REST API 통합 테스트: 실제 Tomcat + Postgres + S3 호환 스토리지, 로그인 토큰으로 호출.
 * 테스트마다 카메라 id 와 사용자를 새로 써서 version 이 1 부터 시작한다(테스트 간 간섭 없음).
 *
 * <p>4d-1c: 얼굴 데이터는 카메라 소유자(USER)만 다룬다 → 준비 단계에서 사용자를 가입시키고 카메라를 소유하게 한다.
 * 소유 관계는 cameras 행을 직접 넣어 만든다(출고·claim API 자체는 CameraTests 가 검증). 남의 데이터 격리는
 * {@link ProfileOwnershipTests}.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.grpc.server.port=0",
        "spatialcam.auth.admin-password=" + ProfileApiTests.PASSWORD,
        "spatialcam.auth.jwt-secret=dGVzdC1qd3Qtc2VjcmV0LTAxMjM0NTY3ODlhYmNkZWY="
})
@Import({TestcontainersConfiguration.class, S3TestcontainersConfiguration.class})
class ProfileApiTests {

    static final String PASSWORD = "quiet-profile-river";   // 사용자 비밀번호 (19자, 정책 통과)

    @Value("${local.server.port}")
    int port;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    UnknownStore unknownStore;

    @Autowired
    ObjectStorage storage;

    private RestClient http;
    private String username;
    private String camera;

    @BeforeEach
    void setUp() {
        RestClient anonymous = RestClient.builder().baseUrl("http://localhost:" + port)
                .defaultStatusHandler(HttpStatusCode::isError, (req, res) -> { }).build();
        username = "u" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        assertThat(anonymous.post().uri("/api/auth/signup").contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("username", username, "password", PASSWORD, "privacyConsent", true))
                .retrieve().toBodilessEntity().getStatusCode().value()).isEqualTo(201);
        String token = (String) anonymous.post().uri("/api/auth/login")
                .contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("username", username, "password", PASSWORD))
                .retrieve().body(Map.class).get("access_token");
        http = anonymous.mutate().defaultHeader(HttpHeaders.AUTHORIZATION, "Bearer " + token).build();
        camera = "cam-" + UUID.randomUUID();
        own(camera);
    }

    // ---------------------------------------------------------------- 인증

    @Test
    void apiRequiresToken() {
        int status = RestClient.builder().baseUrl("http://localhost:" + port)
                .defaultStatusHandler(HttpStatusCode::isError, (req, res) -> { }).build()
                .get().uri("/api/unknowns").retrieve().toBodilessEntity().getStatusCode().value();
        assertThat(status).isEqualTo(401);
    }

    // ---------------------------------------------------------------- 후보 목록

    @Test
    void unassignedUnknownIsListedWithDownloadableSnapshot() throws Exception {
        byte[] jpeg = randomBytes(1_500);
        String id = seedUnknown("unknown-3", jpeg);

        Map<String, Object> item = unknowns().stream()
                .filter(u -> id.equals(u.get("eventId"))).findFirst().orElseThrow();

        assertThat(item).containsEntry("localId", "unknown-3").containsEntry("cameraId", camera);
        // 브라우저가 하듯 presigned URL 로 서버를 거치지 않고 스토리지에서 직접 받는다
        HttpResponse<byte[]> res = HttpClient.newHttpClient().send(
                HttpRequest.newBuilder(URI.create((String) item.get("snapshotUrl"))).build(),
                HttpResponse.BodyHandlers.ofByteArray());
        assertThat(res.statusCode()).isEqualTo(200);
        assertThat(res.body()).isEqualTo(jpeg);
    }

    // ---------------------------------------------------------------- 제안 ("혹시 이 사람?") 풀기

    @Test
    void suggestedLocalIdResolvesToTheRegisteredPerson() {
        String momsDetection = seedUnknown("unknown-3", randomBytes(100));
        String mom = register("엄마", momsDetection);
        String candidate = seedCandidate(camera, "unknown-8", Instant.now(), "unknown-3", 0.71f);

        Map<String, Object> s = suggestionOf(candidate);
        assertThat(s).containsEntry("profileId", mom).containsEntry("name", "엄마")
                .containsEntry("localId", "unknown-3").containsEntry("targetEventId", momsDetection);
        assertThat(((Number) s.get("score")).doubleValue()).isCloseTo(0.71, within(1e-6));

        // 이름을 바꾸면 다음 조회에 바로 반영된다 (이름은 저장해 두지 않고 매번 원본에서 푼다)
        http.patch().uri("/api/profiles/" + mom).contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("name", "어머니")).retrieve().toBodilessEntity();
        assertThat(suggestionOf(candidate)).containsEntry("profileId", mom).containsEntry("name", "어머니");
    }

    @Test
    void unresolvedLocalIdIsReturnedAsTheEdgeSentIt() {
        String other = seedUnknown("unknown-4", randomBytes(100));        // 아직 이름 없는 다른 후보
        String candidate = seedCandidate(camera, "unknown-9", Instant.now(), "unknown-4", 0.6f);
        String noSuggestion = seedUnknown("unknown-10", randomBytes(100));   // 엣지 갤러리가 비어 있었음

        // 이름은 못 풀어도 비슷한 후보가 어느 감지인지는 서버가 정한다 — 화면이 localId 로 다시 찾지 않게
        assertThat(suggestionOf(candidate)).containsEntry("profileId", "unknown-4").containsEntry("name", null)
                .containsEntry("localId", "unknown-4").containsEntry("targetEventId", other);
        assertThat(unknowns().stream().filter(u -> noSuggestion.equals(u.get("eventId"))).findFirst().orElseThrow())
                .containsEntry("suggestion", null);
    }

    @Test
    void deletedPersonIsNotSuggestedAtAll() {
        // 12-04 시험 F1: testD 를 지운 뒤에도 후보가 suggestion=p-…(삭제된 id) 로 나왔다
        String dad = register("아빠", seedUnknown("unknown-5", randomBytes(100)));
        String viaLocal = seedCandidate(camera, "unknown-11", Instant.now(), "unknown-5", 0.6f);
        String viaServerId = seedCandidate(camera, "unknown-12", Instant.now(), dad, 0.6f);
        String mom = register("엄마", seedUnknown("unknown-50", randomBytes(100)));
        String stillAlive = seedCandidate(camera, "unknown-51", Instant.now(), mom, 0.7f);
        http.delete().uri("/api/profiles/" + dad).retrieve().toBodilessEntity();

        // 로컬 id 의 대상 감지는 지워진 후보다 — 이름 없는 "다른 후보와 비슷함" 으로도 남기지 않는다
        assertThat(suggestionOrNull(viaLocal)).isNull();
        // 서버 id 로 직접 온 제안: 삭제된 id 를 내보내지 않는다
        assertThat(suggestionOrNull(viaServerId)).isNull();
        // 다른 사람을 가리키는 제안은 그대로
        assertThat(suggestionOf(stillAlive)).containsEntry("profileId", mom).containsEntry("name", "엄마");
    }

    @Test
    void suggestionByServerProfileIdKeepsItAndHasNoLocalId() {
        String mom = register("엄마", seedUnknown("unknown-13", randomBytes(100)));
        String candidate = seedCandidate(camera, "unknown-14", Instant.now(), mom, 0.8f);   // 5단계 동기화 이후의 모양

        assertThat(suggestionOf(candidate)).containsEntry("profileId", mom).containsEntry("name", "엄마")
                .containsEntry("localId", null).containsEntry("targetEventId", null);
    }

    @Test
    void sameLocalIdLinkedTwiceFollowsTheMostRecentDetection() {
        // 엣지가 재시작해 로컬 id 를 다시 쓰면 같은 unknown-6 이 다른 사람에게 묶일 수 있다 — 피드와 같은 규칙(최근 감지)
        Instant now = Instant.now();
        String older = register("민수", seedCandidate(camera, "unknown-6", now.minusSeconds(3600), null, -1f));
        String newer = register("지수", seedCandidate(camera, "unknown-6", now.minusSeconds(60), null, -1f));
        String candidate = seedCandidate(camera, "unknown-15", now, "unknown-6", 0.5f);

        assertThat(suggestionOf(candidate)).containsEntry("profileId", newer).containsEntry("name", "지수");
        assertThat(older).isNotEqualTo(newer);
    }

    @Test
    void localIdIsResolvedOnlyWithinTheSameCamera() {
        String otherCameraId = "cam-other-" + UUID.randomUUID();
        own(otherCameraId);   // 내 다른 카메라 — 로컬 id 는 카메라마다 따로 매겨진다
        register("엄마", seedUnknownOn(otherCameraId, "unknown-16", randomBytes(100)));
        String candidate = seedCandidate(camera, "unknown-17", Instant.now(), "unknown-16", 0.6f);

        assertThat(suggestionOf(candidate)).containsEntry("profileId", "unknown-16").containsEntry("name", null)
                .containsEntry("targetEventId", null);   // 다른 카메라의 감지는 가리키지 않는다
    }

    @Test
    void reusedLocalIdWhoseLatestDetectionIsUnassignedIsNotResolved() {
        // 엣지가 재시작해 unknown-20 을 새 사람 X 에게 다시 씀 — 예전 "엄마" 로 풀면 잘못된 attach → 임베딩 오염
        Instant now = Instant.now();
        register("엄마", seedCandidate(camera, "unknown-20", now.minusSeconds(3600), null, -1f));
        seedCandidate(camera, "unknown-20", now.minusSeconds(60), null, -1f);   // X, 아직 이름 없음
        String candidate = seedCandidate(camera, "unknown-21", now, "unknown-20", 0.6f);

        assertThat(suggestionOf(candidate)).containsEntry("profileId", "unknown-20").containsEntry("name", null)
                .containsEntry("localId", "unknown-20");
    }

    @Test
    void candidateDetectedBeforeTheReuseIsSuggestedTheEarlierPerson() {
        // as-of: 엣지는 후보를 감지한 그때의 갤러리와 비교했다 — 그 뒤에 번호가 재사용돼도 그 후보의 제안은 엄마
        Instant now = Instant.now();
        String momsDetection = seedCandidate(camera, "unknown-26", now.minusSeconds(3600), null, -1f);
        String mom = register("엄마", momsDetection);
        String early = seedCandidate(camera, "unknown-27", now.minusSeconds(1800), "unknown-26", 0.6f);
        String x = seedCandidate(camera, "unknown-26", now.minusSeconds(60), null, -1f);   // 재사용: 새 사람 X
        String late = seedCandidate(camera, "unknown-28", now, "unknown-26", 0.6f);

        assertThat(suggestionOf(early)).containsEntry("profileId", mom).containsEntry("name", "엄마")
                .containsEntry("localId", "unknown-26").containsEntry("targetEventId", momsDetection);
        // 같은 로컬 id 라도 X 의 감지 — 화면이 localId 로 찾으면 구분할 수 없다
        assertThat(suggestionOf(late)).containsEntry("profileId", "unknown-26").containsEntry("name", null)
                .containsEntry("targetEventId", x);
    }

    @Test
    void latestLinkToADeletedPersonDoesNotFallBackToAnOlderOne() {
        Instant now = Instant.now();
        register("민수", seedCandidate(camera, "unknown-22", now.minusSeconds(3600), null, -1f));
        String jisusDetection = seedCandidate(camera, "unknown-22", now.minusSeconds(60), null, -1f);
        String jisu = register("지수", jisusDetection);
        String candidate = seedCandidate(camera, "unknown-23", now, "unknown-22", 0.6f);
        http.delete().uri("/api/profiles/" + jisu).retrieve().toBodilessEntity();

        // 최신 행(지수, 삭제됨) 이 기준 — 더 오래된 민수로 내려가 민수를 권하지도, 지워진 지수 행을 가리키지도 않는다
        assertThat(suggestionOrNull(candidate)).isNull();
    }

    @Test
    void deletingAPersonDropsThemFromTheSimilarCandidateLinks() {
        // "비슷한 후보 선택" 은 targetEventId 로 이웃을 묶는다 — 그 후보가 지워진 사람에 합쳐졌다가 사람째 지워지면 이웃도 없어야 한다
        Instant now = Instant.now();
        String older = seedCandidate(camera, "unknown-60", now.minusSeconds(120), null, -1f);
        String newer = seedCandidate(camera, "unknown-61", now, "unknown-60", 0.55f);
        assertThat(suggestionOf(newer)).containsEntry("targetEventId", older).containsEntry("name", null);

        String person = register("손님", older);
        assertThat(suggestionOf(newer)).containsEntry("profileId", person).containsEntry("name", "손님");
        http.delete().uri("/api/profiles/" + person).retrieve().toBodilessEntity();

        assertThat(suggestionOrNull(newer)).isNull();
        assertThat(unknowns()).noneMatch(u -> older.equals(u.get("eventId")));   // 지워진 후보는 목록에도 없다
    }

    @Test
    void targetEventIdFollowsTheAsOfBoundaryAndTieBreak() {
        // 서버 as-of 규칙(LocalIdResolution.latestDetection): 후보 감지 시각 + 5 s 이전의 최신, 같은 시각이면 event_id desc
        Instant t = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MILLIS);

        // +5 s 안의 나중 감지는 고른다 (엣지는 감지마다 시각을 따로 찍는다 — 같은 프레임 여유)
        seedCandidate(camera, "unknown-40", t.minusSeconds(60), null, -1f);
        String withinTolerance = seedCandidate(camera, "unknown-40", t.plusSeconds(3), null, -1f);
        String a = seedCandidate(camera, "unknown-41", t, "unknown-40", 0.6f);
        assertThat(suggestionOf(a)).containsEntry("targetEventId", withinTolerance);

        // +5 s 밖은 이 후보 이후의 사람 — 고르지 않는다
        String older = seedCandidate(camera, "unknown-42", t.minusSeconds(60), null, -1f);
        seedCandidate(camera, "unknown-42", t.plusSeconds(6), null, -1f);
        String b = seedCandidate(camera, "unknown-43", t, "unknown-42", 0.6f);
        assertThat(suggestionOf(b)).containsEntry("targetEventId", older);

        // 같은 감지 시각이면 event_id 가 큰 쪽
        String suffix = UUID.randomUUID().toString();
        seedCandidate("tie-a-" + suffix, camera, "unknown-44", t.minusSeconds(60), null, -1f);
        String tieWinner = seedCandidate("tie-b-" + suffix, camera, "unknown-44", t.minusSeconds(60), null, -1f);
        String c = seedCandidate(camera, "unknown-45", t, "unknown-44", 0.6f);
        assertThat(suggestionOf(c)).containsEntry("targetEventId", tieWinner);

        // 이름을 푸는 행과 가리키는 행은 같다 — 예전 행(민수)이 아니라 최신 행(지수)의 이름과 그 행
        register("민수", seedCandidate(camera, "unknown-46", t.minusSeconds(3600), null, -1f));
        String jisusDetection = seedCandidate(camera, "unknown-46", t.minusSeconds(60), null, -1f);
        register("지수", jisusDetection);
        String d = seedCandidate(camera, "unknown-47", t, "unknown-46", 0.6f);
        assertThat(suggestionOf(d)).containsEntry("name", "지수").containsEntry("targetEventId", jisusDetection);
    }

    @Test
    void suggestionPointingAtTheCandidateItselfHasNoTarget() {
        // 엣지가 자기 id 를 제안한 모양 — 규칙이 고르는 행이 후보 자신이면 다른 후보가 없다(더 오래된 행으로 안 내려감)
        Instant now = Instant.now();
        seedCandidate(camera, "unknown-30", now.minusSeconds(600), null, -1f);   // 같은 로컬 id 의 더 오래된 행
        String self = seedCandidate(camera, "unknown-30", now, "unknown-30", 0.9f);

        assertThat(suggestionOf(self)).containsEntry("localId", "unknown-30").containsEntry("targetEventId", null);
    }

    @Test
    void serverIdOfAnotherCameraIsReturnedAsSentWithItAsLocalId() {
        // 프로필은 카메라별 — 다른 카메라(내 것이어도)의 서버 id 는 풀지 않고, 못 푼 로컬 id 와 같은 모양으로 돌려준다
        String otherCameraId = "cam-other-" + UUID.randomUUID();
        own(otherCameraId);
        String mom = register("엄마", seedUnknownOn(otherCameraId, "unknown-24", randomBytes(100)));
        String candidate = seedCandidate(camera, "unknown-25", Instant.now(), mom, 0.6f);

        assertThat(suggestionOf(candidate)).containsEntry("profileId", mom).containsEntry("name", null)
                .containsEntry("localId", mom).containsEntry("targetEventId", null);
    }

    // ---------------------------------------------------------------- 등록 (파편 병합)

    @Test
    void registeringMergesFragmentsIntoOneProfile() {
        String a = seedUnknown("unknown-3", randomBytes(100));
        String b = seedUnknown("unknown-7", randomBytes(100));

        ResponseEntity<Map> res = post("/api/profiles", Map.of("name", " 엄마 ", "unknownEventIds", List.of(a, b)));

        assertThat(res.getStatusCode().value()).isEqualTo(201);
        assertThat(res.getHeaders().getLocation()).hasPath("/api/profiles/" + res.getBody().get("profileId"));
        assertThat(res.getBody()).containsEntry("name", "엄마").containsEntry("cameraId", camera);
        assertThat((List<String>) res.getBody().get("localIds")).containsExactly("unknown-3", "unknown-7");
        assertThat(version(res)).isEqualTo(1);
        // 등록된 Unknown 은 후보 목록에서 빠진다
        assertThat(unknowns()).extracting(u -> u.get("eventId")).doesNotContain(a, b);
        // 대표 임베딩: 512-d 단위벡터
        float[] e = embeddingOf((String) res.getBody().get("profileId"));
        assertThat(e).hasSize(512);
        assertThat(Embeddings.norm(e)).isCloseTo(1.0, within(1e-4));
    }

    @Test
    void anUnknownCanBelongToOnlyOneProfile() {
        String a = seedUnknown("unknown-1", randomBytes(100));
        assertThat(post("/api/profiles", Map.of("name", "A", "unknownEventIds", List.of(a)))
                .getStatusCode().value()).isEqualTo(201);

        ResponseEntity<Map> taken = post("/api/profiles", Map.of("name", "B", "unknownEventIds", List.of(a)));
        assertThat(taken.getStatusCode().value()).isEqualTo(409);
        assertThat(taken.getBody()).doesNotContainKey("type");   // reason 없는 409 는 기존 모양 그대로(about:blank 는 생략)
    }

    @Test
    void concurrentRegistrationsOfTheSameUnknownHaveExactlyOneWinner() {
        String a = seedUnknown("unknown-2", randomBytes(100));

        // 두 요청이 동시에 같은 Unknown 을 등록 — 행 잠금 때문에 한쪽만 성공해야 한다
        CompletableFuture<Integer> first = CompletableFuture.supplyAsync(() ->
                post("/api/profiles", Map.of("name", "X", "unknownEventIds", List.of(a))).getStatusCode().value());
        CompletableFuture<Integer> second = CompletableFuture.supplyAsync(() ->
                post("/api/profiles", Map.of("name", "Y", "unknownEventIds", List.of(a))).getStatusCode().value());

        assertThat(List.of(first.join(), second.join())).containsExactlyInAnyOrder(201, 409);
        assertThat(jdbc.sql("select count(*) from profiles where camera_id = ?").param(camera)
                .query(Integer.class).single()).isEqualTo(1);
    }

    @Test
    void invalidRequestsAreRejected() {
        String a = seedUnknown("unknown-4", randomBytes(100));
        String otherCameraId = "cam-other-" + UUID.randomUUID();
        own(otherCameraId);   // 내 다른 카메라 — 남의 카메라였다면 400(혼합)이 아니라 404(없음)가 된다
        String otherCamera = seedUnknownOn(otherCameraId, "unknown-4", randomBytes(100));

        assertThat(post("/api/profiles", Map.of("name", "", "unknownEventIds", List.of(a)))
                .getStatusCode().value()).isEqualTo(400);                                   // 빈 이름
        assertThat(post("/api/profiles", Map.of("name", "A", "unknownEventIds", List.of(a, otherCamera)))
                .getStatusCode().value()).isEqualTo(400);                                   // 카메라 혼합
        assertThat(post("/api/profiles", Map.of("name", "A", "unknownEventIds", List.of("no-such-event")))
                .getStatusCode().value()).isEqualTo(404);                                   // 없는 Unknown
        // 실패한 요청은 아무것도 남기지 않는다 (트랜잭션 롤백)
        assertThat(unknowns()).extracting(u -> u.get("eventId")).contains(a, otherCamera);
    }

    // ---------------------------------------------------------------- 변경마다 version 증가

    @Test
    void renameAttachAndDeleteEachBumpTheCameraVersion() {
        String a = seedUnknown("unknown-5", randomBytes(100));
        String b = seedUnknown("unknown-9", randomBytes(100));
        ResponseEntity<Map> created = post("/api/profiles", Map.of("name", "아빠", "unknownEventIds", List.of(a)));
        assertThat(created.getStatusCode().value()).isEqualTo(201);
        String id = (String) created.getBody().get("profileId");
        assertThat(version(created)).isEqualTo(1);

        ResponseEntity<Map> renamed = http.patch().uri("/api/profiles/" + id)
                .contentType(MediaType.APPLICATION_JSON).body(Map.of("name", "아버지"))
                .retrieve().toEntity(Map.class);
        assertThat(renamed.getBody()).containsEntry("name", "아버지");
        assertThat(version(renamed)).isEqualTo(2);

        // 같은 이름(정규화 뒤)으로 다시 바꾸면 no-op — version·카메라 version 그대로(엣지 재동기화·전체 재렌더링을 부르지 않는다)
        String cameraVersion = """
                select version from camera_profile_versions
                where camera_id = (select camera_id from profiles where profile_id = ?)""";
        long before = jdbc.sql(cameraVersion).param(id).query(Long.class).single();
        ResponseEntity<Map> same = http.patch().uri("/api/profiles/" + id)
                .contentType(MediaType.APPLICATION_JSON).body(Map.of("name", " 아버지 "))
                .retrieve().toEntity(Map.class);
        assertThat(same.getStatusCode().value()).isEqualTo(200);
        assertThat(same.getBody()).containsEntry("name", "아버지");
        assertThat(version(same)).isEqualTo(2);
        assertThat(jdbc.sql(cameraVersion).param(id).query(Long.class).single()).isEqualTo(before);
        // 대소문자만 다른 이름은 표기가 바뀌므로 변경(version +1)
        ResponseEntity<Map> upper = http.patch().uri("/api/profiles/" + id)
                .contentType(MediaType.APPLICATION_JSON).body(Map.of("name", "Dad")).retrieve().toEntity(Map.class);
        assertThat(version(upper)).isEqualTo(3);
        ResponseEntity<Map> lower = http.patch().uri("/api/profiles/" + id)
                .contentType(MediaType.APPLICATION_JSON).body(Map.of("name", "dad")).retrieve().toEntity(Map.class);
        assertThat(lower.getBody()).containsEntry("name", "dad");
        assertThat(version(lower)).isEqualTo(4);

        ResponseEntity<Map> attached = post("/api/profiles/" + id + "/unknowns", Map.of("unknownEventIds", List.of(b)));
        assertThat((List<String>) attached.getBody().get("localIds")).containsExactly("unknown-5", "unknown-9");
        assertThat(version(attached)).isEqualTo(5);

        int deleted = http.delete().uri("/api/profiles/" + id).retrieve().toBodilessEntity().getStatusCode().value();
        assertThat(deleted).isEqualTo(204);

        // tombstone: 목록에서는 빠지지만 행은 남아 version 6 으로 삭제를 기록한다. 식별 정보는 지워진다.
        assertThat(profiles()).extracting(p -> p.get("profileId")).doesNotContain(id);
        Map<String, Object> row = jdbc.sql("""
                        select deleted, name, version, embedding is null as no_embedding from profiles
                        where profile_id = ?""").param(id).query().singleRow();
        assertThat(row).containsEntry("deleted", true).containsEntry("version", 6L)
                .containsEntry("no_embedding", true);
        assertThat(row.get("name")).isNull();
        assertThat(jdbc.sql("select count(*) from unknowns where profile_id = ? and embedding is not null")
                .param(id).query(Integer.class).single()).isZero();
        // 삭제된 프로필은 더 바꿀 수 없다
        assertThat(http.patch().uri("/api/profiles/" + id).contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("name", "x")).retrieve().toBodilessEntity().getStatusCode().value()).isEqualTo(404);
    }

    // ---------------------------------------------------------------- 합쳐진 후보 빼기 (R2)

    /**
     * 뺀 후보는 다시 후보 목록에 나오고, 프로필은 남은 후보로 대표 벡터·사진을 다시 계산한다. version +1, 그 version 이 다시 만들기
     * 표시(rebuild_version)가 된다 — 동기화가 엣지에 Remove+Upsert 쌍을 낸다. 얼굴 데이터는 지우지 않는다.
     */
    @Test
    void detachingACandidateReturnsItToTheCandidateList() {
        String a = seedUnknown("unknown-5", randomBytes(100));
        String b = seedUnknown("unknown-9", randomBytes(200));
        ResponseEntity<Map> created = post("/api/profiles", Map.of("name", "아빠", "unknownEventIds", List.of(a, b)));
        String id = (String) created.getBody().get("profileId");
        float[] onlyA = unitEmbeddingOfUnknown(a);

        ResponseEntity<Map> res = detach(id, b);

        assertThat(res.getStatusCode().value()).as("%s", res.getBody()).isEqualTo(200);
        assertThat((List<String>) res.getBody().get("localIds")).containsExactly("unknown-5");
        assertThat(version(res)).isEqualTo(version(created) + 1);
        assertThat(unknowns()).extracting(u -> u.get("eventId")).contains(b).doesNotContain(a);
        float[] now = embeddingOf(id);
        for (int i = 0; i < now.length; i++) {
            assertThat(now[i]).isCloseTo(onlyA[i], within(1e-5f));
        }
        Map<String, Object> row = jdbc.sql("""
                        select p.rebuild_version, p.snapshot_key, u.detached_from, u.embedding is not null as kept,
                               u.snapshot_status
                        from profiles p, unknowns u where p.profile_id = ? and u.event_id = ?""")
                .param(id).param(b).query().singleRow();
        assertThat(row).containsEntry("rebuild_version", version(res))
                .containsEntry("snapshot_key", "snapshots/" + a + ".jpg")
                .containsEntry("detached_from", id).containsEntry("kept", true)
                .containsEntry("snapshot_status", "stored");
    }

    @Test
    void detachRefusesTheLastCandidateAndUnlinkedOnes() {
        String a = seedUnknown("unknown-5", randomBytes(100));
        String other = seedUnknown("unknown-6", randomBytes(100));
        String id = register("아빠", a);
        String someoneElse = register("엄마", other);
        long before = version(profileById(id));

        ResponseEntity<Map> last = detach(id, a);                                         // 마지막 후보 — 삭제로
        assertThat(last.getStatusCode().value()).isEqualTo(409);
        assertThat(last.getBody()).containsEntry("type", "urn:spatialcam:problem:last-candidate").containsKey("detail");
        assertThat(detach(id, other).getStatusCode().value()).isEqualTo(404);          // 다른 사람의 후보
        assertThat(detach(id, "no-such-event").getStatusCode().value()).isEqualTo(404);
        assertThat(detach("p-no-such", a).getStatusCode().value()).isEqualTo(404);
        assertThat(version(profileById(id))).isEqualTo(before);                         // 아무것도 바뀌지 않음
        assertThat(version(profileById(someoneElse))).isEqualTo(before + 1);
        http.delete().uri("/api/profiles/" + id).retrieve().toBodilessEntity();
        assertThat(detach(id, a).getStatusCode().value()).isEqualTo(404);               // 지워진 사람
    }

    /**
     * 독립 검토 S4: 후보 둘인 사람에서 둘을 동시에 빼면 하나만 성공(200)하고 다른 하나는 마지막 후보라 409 — 잠금 순서(프로필 먼저)
     * 덕에 둘 다 "남은 후보 1개" 로 보고 통과하는 일이 없다. version 은 한 번만 오른다.
     */
    @Test
    void concurrentDetachesLeaveAtLeastOneCandidate() {
        String a = seedUnknown("unknown-5", randomBytes(100));
        String b = seedUnknown("unknown-9", randomBytes(100));
        ResponseEntity<Map> created = post("/api/profiles", Map.of("name", "아빠", "unknownEventIds", List.of(a, b)));
        String id = (String) created.getBody().get("profileId");

        CompletableFuture<ResponseEntity<Map>> first = CompletableFuture.supplyAsync(() -> detach(id, a));
        CompletableFuture<ResponseEntity<Map>> second = CompletableFuture.supplyAsync(() -> detach(id, b));
        List<ResponseEntity<Map>> results = List.of(first.join(), second.join());

        assertThat(results).extracting(r -> r.getStatusCode().value()).containsExactlyInAnyOrder(200, 409);
        assertThat(results).filteredOn(r -> r.getStatusCode().value() == 409).singleElement()
                .satisfies(r -> assertThat(r.getBody()).containsEntry("type", "urn:spatialcam:problem:last-candidate"));
        assertThat(version(profileById(id))).isEqualTo(version(created) + 1);
        assertThat(jdbc.sql("select count(*) from unknowns where profile_id = ?").param(id).query(Integer.class).single())
                .isEqualTo(1);
    }

    /**
     * 불변식(proto rebuild_version): 붙인 후보 때문에 평균이 상쇄돼 엣지가 못 쓰는 값이 되면 붙이기 전 평균을 유지한다. 붙이기 자체는
     * 된다(후보 연결은 사용자 결정). NaN 이 든 후보 벡터는 평균에서 빠진다.
     */
    @Test
    void attachNeverLeavesAnUnusableMeanVector() {
        String a = seedCandidate(camera, "unknown-1", Instant.now(), null, -1f);       // embedding = +e0
        String id = register("아빠", a);
        float[] before = embeddingOf(id);
        float[] opposite = new float[512];
        opposite[0] = -1f;
        String b = "test-" + UUID.randomUUID();
        unknownStore.insertIfAbsent(new UnknownDetection(b, camera, "unknown-2", Instant.now(), opposite, -1f, null));
        float[] nan = new float[512];
        nan[3] = Float.NaN;
        String c = "test-" + UUID.randomUUID();
        unknownStore.insertIfAbsent(new UnknownDetection(c, camera, "unknown-3", Instant.now(), nan, -1f, null));

        ResponseEntity<Map> attached = post("/api/profiles/" + id + "/unknowns", Map.of("unknownEventIds", List.of(b, c)));

        assertThat(attached.getStatusCode().value()).as("%s", attached.getBody()).isEqualTo(200);
        assertThat(embeddingOf(id)).containsExactly(before);
        assertThat(Embeddings.usableByEdge(embeddingOf(id))).isTrue();
    }

    /**
     * 2단계 상쇄(검토 S2): 다시 만든(rv &gt; 0) 프로필에 상쇄 후보를 붙여 대표가 유지된 뒤, 다시 붙여도 지금 저장된 대표를 유지한다 —
     * "붙이기 전 후보로 다시 계산한 평균" 은 이미 상쇄돼 있어 후퇴 대상이 될 수 없다.
     */
    @Test
    void aSecondCancellingAttachKeepsTheStoredVector() {
        String a = candidateWith("unknown-1", axis(0, 1f));
        String x = candidateWith("unknown-2", axis(1, 1f));
        String id = (String) post("/api/profiles", Map.of("name", "아빠", "unknownEventIds", List.of(a, x)))
                .getBody().get("profileId");
        assertThat(detach(id, x).getStatusCode().value()).isEqualTo(200);
        assertThat(jdbc.sql("select rebuild_version from profiles where profile_id = ?").param(id).query(Long.class)
                .single()).isPositive();
        float[] stored = embeddingOf(id);
        assertThat(Embeddings.usableByEdge(stored)).isTrue();

        String cancel = candidateWith("unknown-3", axis(0, -1f));
        assertThat(post("/api/profiles/" + id + "/unknowns", Map.of("unknownEventIds", List.of(cancel)))
                .getStatusCode().value()).isEqualTo(200);
        assertThat(embeddingOf(id)).containsExactly(stored);
        float[] nan = new float[512];
        nan[3] = Float.NaN;
        String broken = candidateWith("unknown-4", nan);
        assertThat(post("/api/profiles/" + id + "/unknowns", Map.of("unknownEventIds", List.of(broken)))
                .getStatusCode().value()).isEqualTo(200);

        assertThat(embeddingOf(id)).containsExactly(stored);
    }

    private String candidateWith(String localId, float[] embedding) {
        String eventId = "test-" + UUID.randomUUID();
        unknownStore.insertIfAbsent(new UnknownDetection(eventId, camera, localId, Instant.now(), embedding, -1f, null));
        return eventId;
    }

    private static float[] axis(int i, float value) {
        float[] v = new float[512];
        v[i] = value;
        return v;
    }

    /** 남은 후보로 엣지가 쓸 벡터를 못 만들면 409 — 다시 만들기 Upsert 에 벡터가 없으면 엣지에서 그 사람이 사라진다. */
    @Test
    void detachRefusesWhenTheRestHaveNoUsableVector() {
        String a = seedUnknown("unknown-5", randomBytes(100));
        String b = seedUnknown("unknown-9", randomBytes(100));
        String id = (String) post("/api/profiles", Map.of("name", "아빠", "unknownEventIds", List.of(a, b)))
                .getBody().get("profileId");
        jdbc.sql("update unknowns set embedding = null where event_id = ?").param(a).update();

        ResponseEntity<Map> res = detach(id, b);
        assertThat(res.getStatusCode().value()).isEqualTo(409);
        assertThat(res.getBody()).containsEntry("type", "urn:spatialcam:problem:invalid-vector");
        assertThat(jdbc.sql("select profile_id from unknowns where event_id = ?").param(b).query(String.class).single())
                .isEqualTo(id);
    }

    /**
     * 뺀 후보에게는 방금 뺀 그 사람을 "혹시 이 사람?" 으로 다시 권하지 않는다. 같은 제안을 가진 다른 후보는 그대로 그 사람.
     * 다른 사람에 붙였다가 빼도 그 표시는 마지막 사람 기준이다(붙일 때 지워진다).
     */
    @Test
    void aDetachedCandidateIsNotSuggestedBackToThatPerson() {
        String momsDetection = seedUnknown("unknown-3", randomBytes(100));
        String mom = register("엄마", momsDetection);
        String detached = seedCandidate(camera, "unknown-8", Instant.now(), "unknown-3", 0.71f);
        String untouched = seedCandidate(camera, "unknown-9", Instant.now(), "unknown-3", 0.70f);
        post("/api/profiles/" + mom + "/unknowns", Map.of("unknownEventIds", List.of(detached)));

        assertThat(detach(mom, detached).getStatusCode().value()).isEqualTo(200);

        assertThat(suggestionOrNull(detached)).isNull();
        assertThat(suggestionOf(untouched)).containsEntry("profileId", mom);

        register("아빠", detached);
        assertThat(jdbc.sql("select detached_from is null from unknowns where event_id = ?").param(detached)
                .query(Boolean.class).single()).isTrue();
    }

    // ---------------------------------------------------------------- 합쳐진 후보 사진 목록·대표 사진 (R2)

    /** 사진 보기 목록: 최근 감지부터, 사진 링크, 지금 대표 사진 표시(자동 = 가장 최근 사진). */
    @Test
    void linkedCandidatesAreListedNewestFirstWithTheRepresentativeMarked() throws Exception {
        String a = seedUnknownAt("unknown-5", randomBytes(100), Instant.now().minusSeconds(60));
        String b = seedUnknownAt("unknown-9", randomBytes(200), Instant.now());
        String id = (String) post("/api/profiles", Map.of("name", "아빠", "unknownEventIds", List.of(a, b)))
                .getBody().get("profileId");

        List<Map<String, Object>> linked = linked(id);

        assertThat(linked).extracting(u -> u.get("eventId")).containsExactly(b, a);
        assertThat(linked).extracting(u -> u.get("representative")).containsExactly(true, false);
        assertThat(linked.get(1)).containsEntry("localId", "unknown-5").containsKey("detectedAt");
        HttpResponse<byte[]> res = HttpClient.newHttpClient().send(
                HttpRequest.newBuilder(URI.create((String) linked.get(1).get("snapshotUrl"))).build(),
                HttpResponse.BodyHandlers.ofByteArray());
        assertThat(res.body()).isEqualTo(randomBytes(100));
        assertThat(profileById(id).getBody()).containsEntry("snapshotPinned", false);
    }

    /**
     * 고른 대표 사진은 후보를 더 붙여도(자동이면 새 사진으로 바뀔 때도) 유지되고, version 은 그대로다. 그 후보를 빼면 자동으로 돌아간다.
     * DELETE 는 자동으로 되돌린다.
     */
    @Test
    void aPinnedPhotoSurvivesAttachAndFallsBackWhenItsCandidateLeaves() {
        String a = seedUnknownAt("unknown-5", randomBytes(100), Instant.now().minusSeconds(60));
        String b = seedUnknownAt("unknown-9", randomBytes(200), Instant.now().minusSeconds(30));
        String c = seedUnknownAt("unknown-7", randomBytes(300), Instant.now());
        ResponseEntity<Map> created = post("/api/profiles", Map.of("name", "아빠", "unknownEventIds", List.of(a, b)));
        String id = (String) created.getBody().get("profileId");

        ResponseEntity<Map> pinned = pin(id, a);
        assertThat(pinned.getStatusCode().value()).as("%s", pinned.getBody()).isEqualTo(200);
        assertThat(pinned.getBody()).containsEntry("snapshotPinned", true);
        assertThat(version(pinned)).isEqualTo(version(created));                   // version 그대로
        assertThat(snapshotKeyOf(id)).isEqualTo("snapshots/" + a + ".jpg");

        post("/api/profiles/" + id + "/unknowns", Map.of("unknownEventIds", List.of(c)));
        assertThat(snapshotKeyOf(id)).isEqualTo("snapshots/" + a + ".jpg");        // 더 새 사진이 와도 고른 것
        assertThat(linked(id)).filteredOn(u -> Boolean.TRUE.equals(u.get("representative")))
                .extracting(u -> u.get("eventId")).containsExactly(a);

        assertThat(detach(id, a).getBody()).containsEntry("snapshotPinned", false);
        assertThat(snapshotKeyOf(id)).isEqualTo("snapshots/" + c + ".jpg");        // 자동 = 가장 최근

        pin(id, b);
        ResponseEntity<Map> unpinned = http.delete().uri("/api/profiles/" + id + "/snapshot").retrieve()
                .toEntity(Map.class);
        assertThat(unpinned.getBody()).containsEntry("snapshotPinned", false);
        assertThat(snapshotKeyOf(id)).isEqualTo("snapshots/" + c + ".jpg");
    }

    /**
     * 원형 영역(V20, 대시보드 계약 12-04): {eventId, crop} = 그 사진 위의 영역, 같은 eventId 재전송 = 영역만 바뀜, crop 키 없음·null =
     * 영역 지움. snapshotCrop 키는 영역이 없어도 응답(목록·PUT·DELETE)에 항상 있다.
     */
    @Test
    void cropIsStoredPerPinnedPhotoAndAbsentOrNullClearsIt() {
        String a = seedUnknown("unknown-5", randomBytes(100));
        String id = register("아빠", a);
        assertThat(profileById(id).getBody()).containsKey("snapshotCrop").containsEntry("snapshotCrop", null);

        ResponseEntity<Map> saved = pinWith(id, Map.of("eventId", a, "crop", crop(0.1, 0.2, 0.5, 0.6)));
        assertThat(saved.getStatusCode().value()).as("%s", saved.getBody()).isEqualTo(200);
        assertThat(saved.getBody().get("snapshotCrop")).isEqualTo(crop(0.1, 0.2, 0.5, 0.6));
        assertThat(cropOf(id)).isEqualTo(crop(0.1, 0.2, 0.5, 0.6));

        assertThat(pinWith(id, Map.of("eventId", a, "crop", crop(0.3, 0.3, 0.4, 0.4))).getBody().get("snapshotCrop"))
                .isEqualTo(crop(0.3, 0.3, 0.4, 0.4));                                  // 같은 사진, 영역만
        ResponseEntity<Map> plain = pin(id, a);                                            // 키 없음 → 지움
        assertThat(plain.getBody()).containsEntry("snapshotCrop", null).containsEntry("snapshotPinned", true);

        pinWith(id, Map.of("eventId", a, "crop", crop(0.3, 0.3, 0.4, 0.4)));
        java.util.HashMap<String, Object> explicitNull = new java.util.HashMap<>();
        explicitNull.put("eventId", a);
        explicitNull.put("crop", null);
        assertThat(pinWith(id, explicitNull).getBody()).containsEntry("snapshotCrop", null);   // 기본으로

        // 여유(1e-6) 안의 경계 넘침은 받되 [0, 1] 안으로 잘라 저장한다(검토 N-1)
        pinWith(id, Map.of("eventId", a, "crop", crop(-5e-7, 0.5, 0.5, 0.5000005)));
        assertThat(cropOf(id)).isEqualTo(crop(0.0, 0.5, 0.5, 0.5));
    }

    @Test
    void cropValidation() {
        String a = seedUnknown("unknown-5", randomBytes(100));
        String id = register("아빠", a);

        for (Map<String, Object> bad : List.<Map<String, Object>>of(crop(-0.01, 0, 0.5, 0.5), crop(0, -0.01, 0.5, 0.5),
                crop(0, 0, 0.04, 0.5), crop(0, 0, 0.5, 0.04), crop(0.6, 0, 0.5, 0.5), crop(0, 0.6, 0.5, 0.5),
                Map.<String, Object>of("x", 0.1, "y", 0.1, "w", 0.5))) {
            ResponseEntity<Map> r = pinWith(id, Map.of("eventId", a, "crop", bad));
            assertThat(r.getStatusCode().value()).as("%s -> %s", bad, r.getBody()).isEqualTo(400);
        }
        assertThat(cropOf(id)).isNull();
        assertThat(jdbc.sql("select snapshot_event_id is null from profiles where profile_id = ?").param(id)
                .query(Boolean.class).single()).isTrue();                             // 400 은 사진도 바꾸지 않는다

        ResponseEntity<Map> edge = pinWith(id, Map.of("eventId", a, "crop", crop(0.5, 0.95, 0.5000005, 0.05)));
        assertThat(edge.getStatusCode().value()).as("%s", edge.getBody()).isEqualTo(200);   // 1e-6 여유, 정사각 검사 없음
        assertThat(pinWith(id, Map.of("eventId", a, "crop", crop(0, 0, 1, 1))).getStatusCode().value()).isEqualTo(200);
    }

    /** 영역이 지워지는 경우: 되돌리기(DELETE), 고른 후보를 뺌, 자동 대표가 바뀜, 사람 삭제(지우기). 사진이 그대로면 유지. */
    @Test
    void cropIsClearedWheneverTheRepresentativePhotoGoesAway() {
        Instant t = Instant.parse("2026-12-04T01:00:00Z");
        String a = seedUnknownAt("unknown-1", randomBytes(100), t);
        String b = seedUnknownAt("unknown-2", randomBytes(100), t.plusSeconds(60));
        String id = (String) post("/api/profiles", Map.of("name", "아빠", "unknownEventIds", List.of(a, b)))
                .getBody().get("profileId");

        // 되돌리기
        pinWith(id, Map.of("eventId", a, "crop", crop(0.1, 0.1, 0.5, 0.5)));
        assertThat(http.delete().uri("/api/profiles/" + id + "/snapshot").retrieve().toEntity(Map.class).getBody())
                .containsEntry("snapshotCrop", null).containsEntry("snapshotPinned", false);

        // 고른 사진이 그대로면(다른 후보를 붙여도) 유지, 고른 후보를 빼면 지움
        pinWith(id, Map.of("eventId", a, "crop", crop(0.1, 0.1, 0.5, 0.5)));
        String c = seedUnknownAt("unknown-3", randomBytes(100), t.plusSeconds(120));
        post("/api/profiles/" + id + "/unknowns", Map.of("unknownEventIds", List.of(c)));
        assertThat(cropOf(id)).isEqualTo(crop(0.1, 0.1, 0.5, 0.5));
        assertThat(detach(id, a).getStatusCode().value()).isEqualTo(200);
        assertThat(cropOf(id)).isNull();

        // 자동 모드에서 대표가 바뀜(더 최근 후보가 붙음) — 영역은 그 사진의 것이므로 지운다
        jdbc.sql("""
                update profiles set snapshot_crop_x = 0.1, snapshot_crop_y = 0.1, snapshot_crop_w = 0.5, snapshot_crop_h = 0.5
                where profile_id = ?""").param(id).update();
        String autoBefore = snapshotKeyOf(id);
        String newest = seedUnknownAt("unknown-4", randomBytes(100), t.plusSeconds(600));
        post("/api/profiles/" + id + "/unknowns", Map.of("unknownEventIds", List.of(newest)));
        assertThat(snapshotKeyOf(id)).isNotEqualTo(autoBefore);
        assertThat(cropOf(id)).isNull();

        // 사람 삭제(지우기)
        pinWith(id, Map.of("eventId", newest, "crop", crop(0.1, 0.1, 0.5, 0.5)));
        http.delete().uri("/api/profiles/" + id).retrieve().toBodilessEntity();
        assertThat(jdbc.sql("select snapshot_crop_x is null and snapshot_crop_h is null from profiles where profile_id = ?")
                .param(id).query(Boolean.class).single()).isTrue();
    }

    @Test
    void pinningRequiresALinkedCandidateWithAPhoto() {
        String a = seedUnknown("unknown-5", randomBytes(100));
        String noPhoto = seedCandidate(camera, "unknown-6", Instant.now(), null, -1f);   // 사진 업로드 전
        String other = seedUnknown("unknown-8", randomBytes(100));
        String id = (String) post("/api/profiles", Map.of("name", "아빠", "unknownEventIds", List.of(a, noPhoto)))
                .getBody().get("profileId");

        ResponseEntity<Map> unavailable = pin(id, noPhoto);
        assertThat(unavailable.getStatusCode().value()).isEqualTo(409);
        assertThat(unavailable.getBody()).containsEntry("type", "urn:spatialcam:problem:snapshot-unavailable");
        assertThat(pin(id, other).getStatusCode().value()).isEqualTo(404);           // 이 사람의 후보가 아님
        assertThat(pin("p-no-such", a).getStatusCode().value()).isEqualTo(404);
        assertThat(http.put().uri("/api/profiles/" + id + "/snapshot").contentType(MediaType.APPLICATION_JSON)
                .body(Map.of()).retrieve().toBodilessEntity().getStatusCode().value()).isEqualTo(400);
        assertThat(linked(id)).filteredOn(u -> noPhoto.equals(u.get("eventId")))
                .singleElement().satisfies(u -> assertThat(u.get("snapshotUrl")).isNull());
        assertThat(http.get().uri("/api/profiles/p-no-such/unknowns").retrieve().toBodilessEntity()
                .getStatusCode().value()).isEqualTo(404);
    }

    /** 사람을 지우면 고른 사진 표시도 함께 지워진다(얼굴 데이터 삭제와 같은 트랜잭션). */
    @Test
    void deletingThePersonClearsThePin() {
        String a = seedUnknown("unknown-5", randomBytes(100));
        String id = register("아빠", a);
        pin(id, a);

        http.delete().uri("/api/profiles/" + id).retrieve().toBodilessEntity();

        assertThat(jdbc.sql("select snapshot_event_id is null and snapshot_key is null from profiles where profile_id = ?")
                .param(id).query(Boolean.class).single()).isTrue();
    }

    /** 6-3 A 검토 M1: 유니코드 공백(NBSP·U+2007·U+202F)뿐인 이름은 빈 이름 — 만들기·이름 변경 모두 400. */
    @Test
    void namesMadeOfUnicodeSpacesAreRejected() {
        String a = seedUnknown("unknown-5", randomBytes(100));
        assertThat(post("/api/profiles", Map.of("name", "\u00a0\u2007\u202f", "unknownEventIds", List.of(a)))
                .getStatusCode().value()).isEqualTo(400);
        ResponseEntity<Map> created = post("/api/profiles", Map.of("name", "\u00a0엄마\u202f", "unknownEventIds", List.of(a)));
        assertThat(created.getStatusCode().value()).isEqualTo(201);
        assertThat(created.getBody()).containsEntry("name", "엄마");                   // 저장도 정규화된 값
        String id = (String) created.getBody().get("profileId");

        assertThat(http.patch().uri("/api/profiles/" + id).contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("name", "\u00a0")).retrieve().toBodilessEntity().getStatusCode().value()).isEqualTo(400);
        // 6-3 C 검토 N-7: 만들기(POST)도 보이지 않는 이름 거부
        for (String invisible : List.of("\u200b", "\u3164", "\ufeff\u115f")) {
            assertThat(post("/api/profiles", Map.of("name", invisible, "unknownEventIds",
                    List.of(seedUnknown("unknown-6", randomBytes(100))))).getStatusCode().value())
                    .as("U+%04X", (int) invisible.charAt(0)).isEqualTo(400);
        }
        // 검토 S-2: 화면에 안 보이는 글자뿐인 이름(폭 없는 공백·BOM·한글 채움 문자·NEL)
        for (String invisible : List.of("\u200b", "\ufeff", "\u3164", "\u115f\u1160", "\uffa0", "\u0085")) {
            assertThat(http.patch().uri("/api/profiles/" + id).contentType(MediaType.APPLICATION_JSON)
                    .body(Map.of("name", invisible)).retrieve().toBodilessEntity().getStatusCode().value())
                    .as("U+%04X", (int) invisible.charAt(0)).isEqualTo(400);
        }
    }

    // ---------------------------------------------------------------- helpers

    /** 이 테스트의 사용자가 cameraId 를 소유한 상태를 만든다 (출고 + claim 이 남기는 상태). */
    private void own(String cameraId) {
        jdbc.sql("""
                        insert into cameras (camera_id, secret_hash, owner_id, claimed_at)
                        values (:camera, '{noop}unused', (select id from users where username = :user), now())
                        """)
                .param("camera", cameraId).param("user", username).update();
    }

    private String seedUnknown(String localId, byte[] jpeg) {
        return seedUnknownOn(camera, localId, jpeg);
    }

    /** 4a 수신 경로가 남기는 상태를 직접 만든다: unknowns 행 + 스토리지의 스냅샷. */
    private String seedUnknownOn(String cameraId, String localId, byte[] jpeg) {
        String eventId = "test-" + UUID.randomUUID();
        float[] embedding = new float[512];
        Random r = new Random(eventId.hashCode());
        for (int i = 0; i < embedding.length; i++) {
            embedding[i] = (float) r.nextGaussian();
        }
        unknownStore.insertIfAbsent(new UnknownDetection(eventId, cameraId, localId,
                Instant.now(), embedding, -1f, null));
        String key = "snapshots/" + eventId + ".jpg";
        storage.put(key, jpeg, "image/jpeg");
        unknownStore.markSnapshotStored(eventId, key);
        return eventId;
    }

    /** 엣지가 "가장 비슷했지만 임계 미달" 후보(bestProfileId, bestScore)를 함께 보낸 감지. bestScore -1 = 비교 대상 없음. */
    private String seedCandidate(String cameraId, String localId, Instant detectedAt, String bestProfileId,
                                 float bestScore) {
        return seedCandidate("test-" + UUID.randomUUID(), cameraId, localId, detectedAt, bestProfileId, bestScore);
    }

    /** event_id 를 정해서 — 같은 감지 시각의 순서(event_id desc)를 시험할 때. */
    private String seedCandidate(String eventId, String cameraId, String localId, Instant detectedAt,
                                 String bestProfileId, float bestScore) {
        float[] embedding = new float[512];
        embedding[0] = 1f;
        unknownStore.insertIfAbsent(new UnknownDetection(eventId, cameraId, localId, detectedAt, embedding,
                bestScore, bestProfileId));
        return eventId;
    }

    private String register(String name, String unknownEventId) {
        ResponseEntity<Map> res = post("/api/profiles", Map.of("name", name, "unknownEventIds", List.of(unknownEventId)));
        assertThat(res.getStatusCode().value()).as("register: %s", res.getBody()).isEqualTo(201);
        return (String) res.getBody().get("profileId");
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> suggestionOf(String eventId) {
        Map<String, Object> item = unknowns().stream().filter(u -> eventId.equals(u.get("eventId")))
                .findFirst().orElseThrow();
        assertThat(item.get("suggestion")).as("suggestion of %s", eventId).isNotNull();
        return (Map<String, Object>) item.get("suggestion");
    }

    private Object suggestionOrNull(String eventId) {
        return unknowns().stream().filter(u -> eventId.equals(u.get("eventId")))
                .findFirst().orElseThrow().get("suggestion");
    }

    private List<Map<String, Object>> unknowns() {
        return http.get().uri("/api/unknowns?limit=200").retrieve().body(List.class);
    }

    private List<Map<String, Object>> profiles() {
        return http.get().uri("/api/profiles").retrieve().body(List.class);
    }

    private ResponseEntity<Map> post(String uri, Map<String, Object> body) {
        return http.post().uri(uri).contentType(MediaType.APPLICATION_JSON).body(body)
                .retrieve().toEntity(Map.class);
    }

    /**
     * 응답의 version. 오류 응답(ProblemDetail)에는 version 이 없다 — NPE 대신 상태 코드와 본문을 보여주며 실패하게
     * 먼저 확인한다 (앞서 404 가 NPE 로 가려졌던 경우).
     */
    private static long version(ResponseEntity<Map> res) {
        assertThat(res.getBody())
                .as("status %s, body %s", res.getStatusCode(), res.getBody())
                .isNotNull()
                .containsKey("version");
        return ((Number) res.getBody().get("version")).longValue();
    }

    private ResponseEntity<Map> pinWith(String profileId, Map<String, Object> body) {
        return http.put().uri("/api/profiles/" + profileId + "/snapshot").contentType(MediaType.APPLICATION_JSON)
                .body(body).retrieve().toEntity(Map.class);
    }

    private static Map<String, Object> crop(double x, double y, double w, double h) {
        return Map.of("x", x, "y", y, "w", w, "h", h);
    }

    private Object cropOf(String profileId) {
        return profileById(profileId).getBody().get("snapshotCrop");
    }

    private ResponseEntity<Map> pin(String profileId, String eventId) {
        return http.put().uri("/api/profiles/" + profileId + "/snapshot").contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("eventId", eventId)).retrieve().toEntity(Map.class);
    }

    private List<Map<String, Object>> linked(String profileId) {
        return http.get().uri("/api/profiles/" + profileId + "/unknowns").retrieve().body(List.class);
    }

    private String snapshotKeyOf(String profileId) {
        return jdbc.sql("select snapshot_key from profiles where profile_id = ?").param(profileId)
                .query(String.class).single();
    }

    /** 감지 시각을 정해서 — 자동 대표 사진(가장 최근)과 목록 순서를 시험할 때. */
    private String seedUnknownAt(String localId, byte[] jpeg, Instant detectedAt) {
        String eventId = "test-" + UUID.randomUUID();
        float[] embedding = new float[512];
        Random r = new Random(eventId.hashCode());
        for (int i = 0; i < embedding.length; i++) {
            embedding[i] = (float) r.nextGaussian();
        }
        unknownStore.insertIfAbsent(new UnknownDetection(eventId, camera, localId, detectedAt, embedding, -1f, null));
        String key = "snapshots/" + eventId + ".jpg";
        storage.put(key, jpeg, "image/jpeg");
        unknownStore.markSnapshotStored(eventId, key);
        return eventId;
    }

    private ResponseEntity<Map> detach(String profileId, String eventId) {
        return http.delete().uri("/api/profiles/" + profileId + "/unknowns/" + eventId).retrieve().toEntity(Map.class);
    }

    @SuppressWarnings("unchecked")
    private ResponseEntity<Map> profileById(String profileId) {
        Map<String, Object> p = profiles().stream().filter(x -> profileId.equals(x.get("profileId"))).findFirst()
                .orElseThrow();
        return ResponseEntity.ok(p);
    }

    /** 감지 하나의 임베딩을 단위벡터로 — 후보 하나만 남은 프로필의 대표 벡터(평균 방향)와 같아야 한다. */
    private float[] unitEmbeddingOfUnknown(String eventId) {
        Float[] boxed = jdbc.sql("select embedding from unknowns where event_id = ?").param(eventId)
                .query((rs, n) -> (Float[]) rs.getArray(1).getArray()).single();
        double sq = 0;
        for (Float x : boxed) {
            sq += (double) x * x;
        }
        float[] unit = new float[boxed.length];
        for (int i = 0; i < boxed.length; i++) {
            unit[i] = (float) (boxed[i] / Math.sqrt(sq));
        }
        return unit;
    }

    private float[] embeddingOf(String profileId) {
        Float[] boxed = jdbc.sql("select embedding from profiles where profile_id = ?").param(profileId)
                .query((rs, n) -> (Float[]) rs.getArray(1).getArray()).single();
        float[] values = new float[boxed.length];
        for (int i = 0; i < boxed.length; i++) {
            values[i] = boxed[i];
        }
        return values;
    }

    private static byte[] randomBytes(int n) {
        byte[] b = new byte[n];
        new Random(n).nextBytes(b);
        return b;
    }
}