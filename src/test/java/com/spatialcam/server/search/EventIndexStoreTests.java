package com.spatialcam.server.search;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.Types;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.postgresql.PostgreSQLContainer;

import com.spatialcam.server.TestcontainersConfiguration;
import com.spatialcam.server.search.EventIndexStore.Task;

/**
 * 인덱싱 장부의 의미: 무엇이 "할 일" 로 나오는가(due), 성공·실패·리셋 기록이 그것을 어떻게 바꾸는가.
 * due 는 카메라 범위가 없는 전역 질의라 다른 테스트의 이벤트와 섞이지 않게 <b>테스트마다 새 스키마</b>(최신까지 migrate)에서
 * store 를 직접 만든다. 컨테이너는 Spring 테스트 컨텍스트의 것을 같이 쓴다.
 */
@Import(TestcontainersConfiguration.class)
@SpringBootTest(properties = "spring.grpc.server.port=0")
class EventIndexStoreTests {

    private static final Instant T0 = Instant.parse("2026-11-20T12:00:00Z");

    @Autowired
    PostgreSQLContainer postgres;

    String schema;
    JdbcClient db;
    JdbcEventIndexStore store;

    @BeforeEach
    void freshSchema() {
        schema = "evidx_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        Flyway.configure()
                .dataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())
                .schemas(schema)
                .locations("classpath:db/migration")
                .load()
                .migrate();
        DriverManagerDataSource ds = new DriverManagerDataSource(postgres.getJdbcUrl(), postgres.getUsername(),
                postgres.getPassword());
        ds.setSchema(schema);
        db = JdbcClient.create(ds);
        store = new JdbcEventIndexStore(db);
    }

    @AfterEach
    void dropSchema() {
        db.sql("drop schema if exists " + schema + " cascade").update();
    }

    @Test
    void indexableEventsWithoutARowAreDueNewestFirst() {
        event("e-loiter", 1, T0.minusSeconds(30));
        event("e-fall", 2, T0.minusSeconds(10));
        event("e-transit", 3, T0.minusSeconds(20));
        event("e-unknown", 4, T0.minusSeconds(5));     // UNKNOWN_DETECTED — 렌더링 대상 아님
        event("e-future-type", 9, T0.minusSeconds(1)); // 서버가 모르는 종류

        List<Task> due = due(T0, 10);

        assertThat(due).extracting(Task::eventId).containsExactly("e-fall", "e-transit", "e-loiter");
        Task fall = due.get(0);
        assertThat(fall.cameraId()).isEqualTo("cam-1");
        assertThat(fall.type()).isEqualTo(2);
        assertThat(fall.wallTime()).isEqualTo(T0.minusSeconds(10));
        assertThat(fall.needsText()).isTrue();
        assertThat(fall.needsImage()).isFalse();        // 클립 없음
        assertThat(fall.pointExists()).isFalse();
        assertThat(fall.textHash()).isNull();
        assertThat(fall.textGeneration()).isZero();
        assertThat(fall.attempts()).isZero();
        assertThat(count()).isZero();                   // due 는 읽기만 한다

        assertThat(due(T0, 2)).extracting(Task::eventId).containsExactly("e-fall", "e-transit");
    }

    @Test
    void keyframeAddsImageWorkWhicheverArrivesFirst() {
        clip("e-clip-first", "keyframes/e-clip-first.jpg");   // 클립이 메타보다 먼저 (clips 에는 FK 없음)
        event("e-clip-first", 2, T0.minusSeconds(10));
        event("e-no-keyframe", 2, T0.minusSeconds(20));
        clip("e-no-keyframe", null);

        List<Task> due = due(T0, 10);

        assertThat(due).extracting(Task::eventId).containsExactly("e-clip-first", "e-no-keyframe");
        assertThat(due.get(0).needsImage()).isTrue();
        assertThat(due.get(0).keyframeKey()).isEqualTo("keyframes/e-clip-first.jpg");
        assertThat(due.get(1).needsImage()).isTrue();          // 대표 프레임 없는 클립도 한 번 — 워커가 keyframe-absent 로 확정
        assertThat(due.get(1).keyframeKey()).isNull();
    }

    /**
     * V17 클립 연결: 합쳐진 이벤트는 대표 클립을 자기 클립으로 보되 대표 프레임은 없다 → keyframe-absent 경로로 한 번 나오고,
     * skip 기록 뒤 사라졌다가 클립이 재전송되면(updated_at 변경) 다시 나온다. 이벤트가 연결보다 늦게 와도 같다(순서 무관).
     * 다른 카메라가 적은 연결은 무시한다.
     */
    @Test
    void linkedEventsSeeTheMergedClipWithoutAKeyframe() {
        clip("e-rep", "keyframes/e-rep.jpg");
        link("e-extra", "e-rep", "cam-1");
        link("e-foreign", "e-rep", "cam-2");                                 // 다른 카메라 기기가 적은 연결
        event("e-rep", 1, T0.minusSeconds(10));
        event("e-extra", 3, T0.minusSeconds(10));                            // 메타가 연결보다 늦게 도착
        event("e-foreign", 2, T0.minusSeconds(30));

        List<Task> due = due(T0, 10);
        assertThat(due).extracting(Task::eventId).containsExactly("e-rep", "e-extra", "e-foreign");   // 같은 시각 → event_id 내림차순
        Task extra = due.stream().filter(t -> t.eventId().equals("e-extra")).findFirst().orElseThrow();
        Task rep = due.stream().filter(t -> t.eventId().equals("e-rep")).findFirst().orElseThrow();
        Task foreign = due.stream().filter(t -> t.eventId().equals("e-foreign")).findFirst().orElseThrow();
        assertThat(rep.keyframeKey()).isEqualTo("keyframes/e-rep.jpg");
        assertThat(extra.needsImage()).isTrue();
        assertThat(extra.keyframeKey()).isNull();
        assertThat(extra.keyframeAt()).isEqualTo(rep.keyframeAt());          // 판 = 클립 행의 updated_at
        assertThat(foreign.needsImage()).isFalse();                          // 연결이 없는 것과 같다

        assertThat(store.markImageSkipped("e-extra", "keyframe-absent", null)).isTrue();   // null → SOURCE 가 연결로 찾는다
        assertThat(row("e-extra").get("image_source_at")).isNotNull();
        store.markTextIndexed("e-extra", "h", 0, "m", 0, T0);
        assertThat(due(T0, 10)).extracting(Task::eventId).doesNotContain("e-extra");

        db.sql("update clips set updated_at = updated_at + interval '1 second' where event_id = 'e-rep'").update();
        assertThat(due(T0, 10)).extracting(Task::eventId).contains("e-extra");
    }

    /** 이벤트 자신의 클립이 있으면 연결보다 우선한다(병합을 껐다 켠 엣지·자기 클립을 따로 올린 경우). */
    @Test
    void anEventsOwnClipWinsOverALink() {
        clip("e-rep", "keyframes/e-rep.jpg");
        clip("e-self", "keyframes/e-self.jpg");
        link("e-self", "e-rep", "cam-1");
        event("e-self", 2, T0.minusSeconds(10));

        assertThat(due(T0, 10)).singleElement().extracting(Task::keyframeKey).isEqualTo("keyframes/e-self.jpg");
    }

    /** 12-03: 대표 프레임 없는 클립(늦은 이벤트)은 skip 기록 뒤 다시 나오지 않고, 대표 프레임과 함께 재전송되면 다시 할 일. */
    @Test
    void aClipWithoutKeyframeIsDueOnceUntilAKeyframeArrives() {
        event("e-late", 2, T0.minusSeconds(10));
        clip("e-late", null);
        store.markTextIndexed("e-late", "h", 0, "m", 0, T0);
        event("e-no-clip", 2, T0.minusSeconds(20));                                   // 클립 아직 없음 — 곧 올 수 있다
        store.markTextIndexed("e-no-clip", "h", 0, "m", 0, T0);

        List<Task> due = due(T0, 10);
        assertThat(due).extracting(Task::eventId).containsExactly("e-late");
        assertThat(store.due(T0, 10, 5, false)).isEmpty();                            // 이미지 꺼짐이면 이미지 할 일 없음

        assertThat(store.markImageSkipped("e-late", "keyframe-absent", due.get(0).keyframeAt())).isTrue();
        assertThat(row("e-late")).containsEntry("image_skipped", "keyframe-absent");
        assertThat(due(T0, 10)).isEmpty();                                            // 영영 "대기" 로 남지 않는다

        db.sql("update clips set keyframe_key = 'keyframes/e-late.jpg', updated_at = updated_at + interval '1 second'"
                + " where event_id = 'e-late'").update();                             // 대표 프레임과 함께 재전송
        List<Task> again = due(T0, 10);
        assertThat(again).extracting(Task::eventId).containsExactly("e-late");
        assertThat(again.get(0).needsImage()).isTrue();
        assertThat(again.get(0).keyframeKey()).isEqualTo("keyframes/e-late.jpg");
        assertThat(again.get(0).imageAttempts()).isZero();
    }

    @Test
    void textThenImageClearsTheWorkAndRecordsWhatWasIndexed() {
        event("e-1", 2, T0.minusSeconds(10));
        clip("e-1", "keyframes/e-1.jpg");
        // 워커는 렌더링 입력과 같은 문장에서 읽은 카메라 version 을 기록한다 — 그 상태(다르면 6-3 C 재렌더링 대상)
        db.sql("insert into camera_profile_versions (camera_id, version) values ('cam-1', 4)").update();

        assertThat(store.markTextIndexed("e-1", "hash-1", 4, "e5-small", 0, T0)).isTrue();

        Task left = due(T0, 10).get(0);
        assertThat(left.needsText()).isFalse();
        assertThat(left.needsImage()).isTrue();
        assertThat(left.pointExists()).isTrue();        // 이후 쓰기는 update_vectors
        assertThat(left.textHash()).isEqualTo("hash-1");

        assertThat(store.markImageIndexed("e-1", "clip-ko", T0.plusSeconds(1))).isTrue();
        assertThat(due(T0.plusSeconds(1), 10)).isEmpty();

        Map<String, Object> row = row("e-1");
        assertThat(row).containsEntry("text_hash", "hash-1").containsEntry("text_profile_version", 4L)
                .containsEntry("text_model", "e5-small").containsEntry("image_model", "clip-ko")
                .containsEntry("attempts", 0).containsEntry("next_attempt_at", null).containsEntry("last_error", null);
        assertThat(row.get("text_indexed_at")).isNotNull();
        assertThat(row.get("image_indexed_at")).isNotNull();
    }

    /**
     * 리뷰 must-fix: image 가 먼저 upsert 로 포인트를 만들면, 다음 text 쓰기는 update_vectors 여야 한다. pointExists 를
     * text_hash 로만 판단하면 text 가 upsert(전체 교체)로 frame 벡터를 지우고, 장부에는 image_indexed_at 이 남아 다시 안 쓴다.
     */
    @Test
    void imageFirstMeansTheTextWriteMustNotReplaceThePoint() {
        event("e-1", 2, T0.minusSeconds(10));
        clip("e-1", "keyframes/e-1.jpg");

        store.markImageIndexed("e-1", "clip-ko", T0);

        Task left = due(T0, 10).get(0);
        assertThat(left.needsText()).isTrue();
        assertThat(left.needsImage()).isFalse();
        assertThat(left.pointExists()).isTrue();        // image 가 만든 포인트 → text 는 update_vectors
        assertThat(left.textHash()).isNull();

        store.markTextIndexed("e-1", "hash-1", 0, "e5-small", left.textGeneration(), T0.plusSeconds(1));
        assertThat(due(T0.plusSeconds(1), 10)).isEmpty();
        assertThat(row("e-1").get("image_indexed_at")).isNotNull();   // image 기록은 그대로
    }

    /**
     * 6-3 D 검토 M-1: 태그 수정은 text_hash 도 비운다 → 다음 렌더링 결과가 예전 hash 와 같아도 재임베딩 생략이 일어나지 않는다(ABA).
     * 이미지 벡터가 없으면 포인트 존재 판단에서 빠져 upsert(그 포인트엔 text 뿐이라 잃는 것 없음), 있으면 update_vectors 그대로.
     */
    @Test
    void aTagEditClearsTheTextHashSoTheNextRenderIsReembedded() {
        event("e-1", 2, T0.minusSeconds(10));
        store.markTextIndexed("e-1", "hash-1", 0, "e5-small", 0, T0);

        assertThat(store.tagEdited("e-1")).isTrue();

        Task again = due(T0, 10).get(0);
        assertThat(again.needsText()).isTrue();
        assertThat(again.textHash()).isNull();
        assertThat(again.pointExists()).isFalse();      // text 뿐인 포인트 → upsert
        assertThat(again.textGeneration()).isEqualTo(1);
        assertThat(again.textModel()).isEqualTo("e5-small");

        event("e-2", 2, T0.minusSeconds(20));
        clip("e-2", "keyframes/e-2.jpg");
        store.markTextIndexed("e-2", "hash-2", 0, "e5-small", 0, T0);
        store.markImageIndexed("e-2", "clip", T0);
        store.tagEdited("e-2");
        Task withImage = due(T0, 10).stream().filter(t -> t.eventId().equals("e-2")).findFirst().orElseThrow();
        assertThat(withImage.textHash()).isNull();
        assertThat(withImage.pointExists()).isTrue();   // 이미지 벡터가 있다 → update_vectors(frame 보존)
    }

    /** 검토 S-2: text 실패 기록 3종은 그 실패를 낸 세대일 때만 — 옛 문장의 실패가 새 문장의 attempts·backoff·hash 를 덮지 않는다. */
    @Test
    void textFailureWritesFromAStaleGenerationAreIgnored() {
        event("e-1", 2, T0.minusSeconds(10));
        store.markTextIndexed("e-1", "hash-1", 0, "e5-small", 0, T0);
        assertThat(due(T0, 10)).isEmpty();                                   // 인덱싱됨
        store.tagEdited("e-1");                                              // 세대 1 (워커는 세대 0 의 실패를 처리 중이었다)

        assertThat(store.recordFailure("e-1", "text 422", T0.plusSeconds(600), 0)).isFalse();
        assertThat(store.postponeText("e-1", "drop failed", T0.plusSeconds(600), 0)).isFalse();
        assertThat(store.giveUpText("e-1", "text 422", T0.plusSeconds(600), 0)).isFalse();
        assertThat(row("e-1")).containsEntry("attempts", 0).containsEntry("next_attempt_at", null)
                .containsEntry("last_error", null).containsEntry("text_model", "e5-small");
        assertThat(due(T0, 10)).extracting(Task::needsText).containsExactly(true);   // 새 문장은 바로 할 일

        assertThat(store.recordFailure("e-1", "text 422", T0.plusSeconds(600), 1)).isTrue();   // 맞는 세대는 기록
        assertThat(row("e-1")).containsEntry("attempts", 1);
        assertThat(store.postponeText("e-1", "drop failed", T0.plusSeconds(700), 1)).isTrue();
        assertThat(store.giveUpText("e-1", "text 422", T0.plusSeconds(800), 1)).isTrue();
        assertThat(row("e-1")).containsEntry("attempts", 2).containsEntry("text_model", null);
    }

    /**
     * 재검토 SF-1: 쓰기 전 무효화 — 같은 세대·hash 있음일 때만 indexed_at·hash 를 비운다(CHECK 유지, profile version·model 그대로).
     * 이미지가 있으면 포인트는 계속 "있음"(update_vectors), 없으면 upsert. 그 사이 태그 수정이 있었으면 건드리지 않는다.
     */
    @Test
    void invalidatingBeforeAWriteClearsTheHashOfThatGenerationOnly() {
        event("e-1", 2, T0.minusSeconds(10));
        store.markTextIndexed("e-1", "hash-1", 4, "e5-small", 0, T0);
        assertThat(store.invalidateTextBeforeWrite("e-1", 1)).isFalse();      // 다른 세대
        assertThat(row("e-1")).containsEntry("text_hash", "hash-1");

        assertThat(store.invalidateTextBeforeWrite("e-1", 0)).isTrue();
        assertThat(row("e-1")).containsEntry("text_hash", null).containsEntry("text_indexed_at", null)
                .containsEntry("text_profile_version", 4L).containsEntry("text_model", "e5-small")
                .containsEntry("text_generation", 0L);
        Task task = due(T0, 10).get(0);
        assertThat(task.needsText()).isTrue();
        assertThat(task.pointExists()).isFalse();                               // text 뿐인 포인트 → upsert
        assertThat(store.invalidateTextBeforeWrite("e-1", 0)).isFalse();      // 이미 비어 있음
        assertThat(store.invalidateTextBeforeWrite("no-row", 0)).isFalse();

        event("e-2", 2, T0.minusSeconds(20));
        clip("e-2", "keyframes/e-2.jpg");
        store.markTextIndexed("e-2", "hash-2", 0, "e5-small", 0, T0);
        store.markImageIndexed("e-2", "clip", T0);
        assertThat(store.invalidateTextBeforeWrite("e-2", 0)).isTrue();
        Task withImage = due(T0, 10).stream().filter(t -> t.eventId().equals("e-2")).findFirst().orElseThrow();
        assertThat(withImage.pointExists()).isTrue();                           // 이미지 벡터 → update_vectors(frame 보존)
        assertThat(withImage.needsImage()).isFalse();
    }

    /** 리뷰 #2: 렌더링 중 태그가 고쳐지면 워커의 옛 결과가 "인덱싱됨" 으로 덮지 못한다. */
    @Test
    void staleRenderCannotOverwriteATagEditMadeMeanwhile() {
        event("e-1", 2, T0.minusSeconds(10));
        store.markTextIndexed("e-1", "hash-1", 0, "e5-small", 0, T0);
        tagEdited("e-1");
        Task task = due(T0, 10).get(0);           // 세대 1 로 렌더링 시작

        tagEdited("e-1");                               // 그 사이 다시 수정 → 세대 2

        assertThat(store.markTextIndexed("e-1", "hash-old", 0, "e5-small", task.textGeneration(), T0)).isFalse();
        Task again = due(T0, 10).get(0);
        assertThat(again.needsText()).isTrue();
        assertThat(again.textGeneration()).isEqualTo(2);
        assertThat(row("e-1")).containsEntry("text_hash", null);        // 옛 결과(hash-old)로 바뀌지 않음 — 태그 수정이 비운 그대로

        assertThat(store.markTextIndexed("e-1", "hash-2", 0, "e5-small", again.textGeneration(), T0)).isTrue();
        assertThat(due(T0, 10)).isEmpty();
    }

    /** 장부 행이 생기기 전(첫 인덱싱 중)에 태그가 고쳐져도 같다 — 태그 수정은 행을 세대 1 로 만든다. */
    @Test
    void tagEditBeforeTheFirstRecordAlsoWins() {
        event("e-1", 2, T0.minusSeconds(10));
        Task task = due(T0, 10).get(0);
        assertThat(task.textGeneration()).isZero();

        tagEdited("e-1");

        assertThat(store.markTextIndexed("e-1", "hash-old", 0, "e5-small", task.textGeneration(), T0)).isFalse();
        assertThat(due(T0, 10).get(0).textGeneration()).isEqualTo(1);
    }

    @Test
    void failuresBackOffCountAndClearOnSuccess() {
        event("e-1", 2, T0.minusSeconds(10));
        Instant retry = T0.plus(Duration.ofSeconds(30));

        assertThat(recordFailure("e-1", "EmbeddingUnavailable 503", retry)).isTrue();   // 행이 없어도 만든다

        assertThat(due(T0, 10)).isEmpty();                                   // backoff 중
        assertThat(due(retry.minusMillis(1), 10)).isEmpty();
        Task again = due(retry, 10).get(0);                                  // 경계 포함
        assertThat(again.attempts()).isEqualTo(1);
        assertThat(again.needsText()).isTrue();

        recordFailure("e-1", "ResourceAccessException", retry.plusSeconds(60));
        assertThat(row("e-1")).containsEntry("attempts", 2).containsEntry("last_error", "ResourceAccessException");

        store.markTextIndexed("e-1", "hash-1", 0, "e5-small", 0, retry.plusSeconds(60));
        assertThat(row("e-1")).containsEntry("attempts", 0).containsEntry("next_attempt_at", null)
                .containsEntry("last_error", null);
    }

    @Test
    void imageFailureAfterTextSuccessKeepsTheIndexedState() {
        event("e-1", 2, T0.minusSeconds(10));
        clip("e-1", "keyframes/e-1.jpg");
        store.markTextIndexed("e-1", "hash-1", 0, "e5-small", 0, T0);

        store.recordImageFailure("e-1", "ImageDecode 422", T0.plusSeconds(30));    // 이미지 작업 실패

        assertThat(due(T0.plusSeconds(29), 10)).isEmpty();                         // image backoff 중, text 는 끝남
        Task left = due(T0.plusSeconds(30), 10).get(0);
        assertThat(left.needsText()).isFalse();
        assertThat(left.needsImage()).isTrue();
        assertThat(left.pointExists()).isTrue();
        assertThat(left.textHash()).isEqualTo("hash-1");
        assertThat(left.attempts()).isZero();
        assertThat(left.imageAttempts()).isEqualTo(1);
    }

    /** V13: 이미지 실패·포기가 텍스트 작업(이름 변경·태그 수정 재렌더링)을 막지 않는다 — 반대도 마찬가지. */
    @Test
    void imageAndTextFailuresAreCountedApart() {
        event("e-1", 2, T0.minusSeconds(10));
        clip("e-1", "keyframes/e-1.jpg");
        for (int i = 0; i < 5; i++) {
            store.recordImageFailure("e-1", "ImageDecode 422", T0);                 // 이미지 포기(5회)
        }

        Task t = due(T0, 10).get(0);
        assertThat(t.needsText()).isTrue();                                          // 텍스트는 그대로 할 일
        assertThat(t.needsImage()).isFalse();
        assertThat(t.attempts()).isZero();

        store.markTextIndexed("e-1", "h", 0, "m", 0, T0);
        assertThat(due(T0, 10)).isEmpty();                                           // 이미지는 포기, 텍스트는 끝
        tagEdited("e-1");
        assertThat(due(T0, 10)).extracting(Task::needsText, Task::needsImage)
                .containsExactly(org.assertj.core.groups.Tuple.tuple(true, false));  // 태그 수정은 텍스트만 되살림

        // 반대: 텍스트 backoff 중에도 이미지는 할 일
        event("e-2", 2, T0.minusSeconds(20));
        clip("e-2", "keyframes/e-2.jpg");
        recordFailure("e-2", "embedding 422", T0.plusSeconds(600));
        Task e2 = due(T0, 10).stream().filter(x -> x.eventId().equals("e-2")).findFirst().orElseThrow();
        assertThat(e2.needsText()).isFalse();
        assertThat(e2.needsImage()).isTrue();
    }

    @Test
    void eachSuccessClearsOnlyItsOwnFailureState() {
        event("e-1", 2, T0.minusSeconds(10));
        clip("e-1", "keyframes/e-1.jpg");
        recordFailure("e-1", "text 422", T0.plusSeconds(60));
        store.recordImageFailure("e-1", "image 422", T0.plusSeconds(60));

        store.markImageIndexed("e-1", "clip-ko", T0);
        assertThat(row("e-1")).containsEntry("image_attempts", 0).containsEntry("image_next_attempt_at", null)
                .containsEntry("attempts", 1).containsEntry("last_error", "image 422");   // text 는 아직 실패 중 → 오류 유지

        store.markTextIndexed("e-1", "h", 0, "m", 0, T0);
        assertThat(row("e-1")).containsEntry("attempts", 0).containsEntry("last_error", null);   // 둘 다 성공 → 비움
    }

    @Test
    void skippedImagesAreNotDueUntilThePointIsReset() {
        event("e-1", 2, T0.minusSeconds(10));
        clip("e-1", "keyframes/e-1.jpg");
        store.markTextIndexed("e-1", "h", 0, "m", 0, T0);

        assertThat(store.markImageSkipped("e-1", "keyframe-missing")).isTrue();

        assertThat(due(T0, 10)).isEmpty();
        assertThat(row("e-1")).containsEntry("image_skipped", "keyframe-missing").containsEntry("image_indexed_at", null);
        assertThat(due(T0, 10)).isEmpty();
        // skip 은 벡터를 쓴 것이 아니다 — 포인트 존재 판단은 text 기록(hash)·image 기록으로만
        tagEdited("e-1");                                                    // text_hash 도 비운다(M-1)
        assertThat(due(T0, 10).get(0).pointExists()).isFalse();              // skip 이 "있음" 으로 세어졌다면 true

        store.resetPoint("e-1");
        Task fresh = due(T0, 10).get(0);
        assertThat(fresh.needsImage()).isTrue();
        assertThat(row("e-1")).containsEntry("image_skipped", null);
        assertThat(store.markImageSkipped("gone", "x")).isFalse();
        assertThat(store.recordImageFailure("gone", "x", T0)).isFalse();
    }

    /** 리뷰 N5·S4: 클립이 다시 오면(대표 프레임 교체) 옛 프레임의 이미지 상태(인덱싱됨·skip·포기)와 무관하게 다시 할 일. */
    @Test
    void aReplacedKeyframeMakesTheImageDueAgainWithFreshAttempts() {
        event("e-done", 2, T0.minusSeconds(10));
        clip("e-done", "keyframes/e-done.jpg");
        store.markTextIndexed("e-done", "h", 0, "m", 0, T0);
        store.markImageIndexed("e-done", "clip", T0);
        event("e-skip", 2, T0.minusSeconds(20));
        clip("e-skip", "keyframes/e-skip.jpg");
        store.markTextIndexed("e-skip", "h", 0, "m", 0, T0);
        store.markImageSkipped("e-skip", "keyframe-missing");
        event("e-gaveup", 2, T0.minusSeconds(30));
        clip("e-gaveup", "keyframes/e-gaveup.jpg");
        store.markTextIndexed("e-gaveup", "h", 0, "m", 0, T0);
        for (int i = 0; i < 5; i++) {
            store.recordImageFailure("e-gaveup", "image 422", T0.plusSeconds(600));
        }
        assertThat(due(T0, 10)).isEmpty();

        db.sql("update clips set updated_at = updated_at + interval '1 second'").update();   // 클립 재전송

        List<Task> again = due(T0, 10);
        assertThat(again).extracting(Task::eventId).containsExactly("e-done", "e-skip", "e-gaveup");
        assertThat(again).allSatisfy(t -> {
            assertThat(t.needsImage()).isTrue();
            assertThat(t.needsText()).isFalse();
            assertThat(t.imageAttempts()).isZero();                                  // 옛 프레임의 실패는 근거가 아니다
            assertThat(t.keyframeAt()).isNotNull();
        });

        // 새 프레임의 첫 실패는 1 부터, 옛 프레임의 인덱싱 기록은 지운다
        Task gaveUp = again.get(2);
        store.recordImageFailure("e-gaveup", "image 422", gaveUp.keyframeAt(), T0.plusSeconds(30));
        assertThat(row("e-gaveup")).containsEntry("image_attempts", 1);
        Task done = again.get(0);
        store.recordImageFailure("e-done", "image 422", done.keyframeAt(), T0.plusSeconds(30));
        assertThat(row("e-done")).containsEntry("image_attempts", 1).containsEntry("image_indexed_at", null)
                .containsEntry("image_model", null);
    }

    /** 처리 도중 클립이 다시 오면 기록한 판이 옛것 → 다음 due 가 새 프레임으로 다시 한다. */
    @Test
    void anImageRecordedForAnOlderKeyframeStaysDue() {
        event("e-1", 2, T0.minusSeconds(10));
        clip("e-1", "keyframes/e-1.jpg");
        store.markTextIndexed("e-1", "h", 0, "m", 0, T0);
        Task seen = due(T0, 10).get(0);

        db.sql("update clips set updated_at = updated_at + interval '1 second'").update();   // 처리 중 재전송
        store.markImageIndexed("e-1", "clip", seen.keyframeAt(), T0);

        assertThat(due(T0, 10)).extracting(Task::needsImage).containsExactly(true);
    }

    /** 리뷰 N1: skip 은 확정 — 이미지 실패 상태와 (텍스트가 실패 중이 아니면) last_error 를 지운다. */
    @Test
    void skippingClearsTheImageFailureState() {
        event("e-1", 2, T0.minusSeconds(10));
        clip("e-1", "keyframes/e-1.jpg");
        store.recordImageFailure("e-1", "storage 404", T0.plusSeconds(60));

        store.markImageSkipped("e-1", "keyframe-missing");

        assertThat(row("e-1")).containsEntry("image_attempts", 0).containsEntry("image_next_attempt_at", null)
                .containsEntry("last_error", null);
    }

    /** 리뷰 S7: text·image 할 일은 각자의 limit — 이미지만 남은 이벤트가 텍스트 배치 자리를 차지하지 않는다. */
    @Test
    void textAndImageWorkHaveSeparateLimits() {
        for (int i = 1; i <= 3; i++) {                                               // 최근: 이미지만 남음
            event("e-img-" + i, 2, T0.minusSeconds(i));
            clip("e-img-" + i, "keyframes/e-img-" + i + ".jpg");
            store.markTextIndexed("e-img-" + i, "h", 0, "m", 0, T0);
        }
        event("e-text-1", 2, T0.minusSeconds(100));                                  // 오래됨: 텍스트 할 일
        event("e-text-2", 2, T0.minusSeconds(200));

        assertThat(store.due(T0, 2, 0, 5, true)).extracting(Task::eventId)
                .containsExactly("e-text-1", "e-text-2");                               // 이미지 쪽만 쉬는 중
        assertThat(store.due(T0, 2, 1, 5, true)).extracting(Task::eventId)
                .containsExactly("e-img-1", "e-text-1", "e-text-2");                    // 합집합, 최근 순
        assertThat(store.due(T0, 1, 2, 5, true)).extracting(Task::eventId)
                .containsExactly("e-img-1", "e-img-2", "e-text-1");
    }

    /** 6-3 C 검토: 포기는 한 문장 — 실패 기록과 text 기록 비우기가 같이, attempts(포기 상태)·image 는 유지. */
    @Test
    void givingUpTextRecordsTheFailureAndClearsTheTextTogether() {
        event("e-1", 2, T0.minusSeconds(10));
        clip("e-1", "keyframes/e-1.jpg");
        store.markTextIndexed("e-1", "h", 3, "m", 0, T0);
        store.markImageIndexed("e-1", "clip", T0);
        for (int i = 0; i < 4; i++) {
            recordFailure("e-1", "x", T0);
        }

        assertThat(giveUpText("e-1", "embedding 422", T0.plusSeconds(60))).isTrue();

        assertThat(row("e-1")).containsEntry("text_hash", null).containsEntry("text_indexed_at", null)
                .containsEntry("text_render_version", null).containsEntry("text_model", null)
                .containsEntry("attempts", 5).containsEntry("last_error", "embedding 422");
        assertThat(row("e-1").get("image_indexed_at")).isNotNull();
        assertThat(due(T0.plusSeconds(3600), 10)).isEmpty();                         // 포기 유지, 이미지는 끝남
        assertThat(giveUpText("no-row", "x", T0)).isFalse();
    }

    /** 미루기는 attempts 를 올리지 않고 다음 시도 시각만. */
    @Test
    void postponingTextKeepsTheAttemptCount() {
        event("e-1", 2, T0.minusSeconds(10));
        recordFailure("e-1", "x", T0);

        assertThat(postponeText("e-1", "drop failed", T0.plusSeconds(60))).isTrue();

        assertThat(row("e-1")).containsEntry("attempts", 1).containsEntry("last_error", "drop failed");
        assertThat(due(T0.plusSeconds(59), 10)).isEmpty();
        assertThat(due(T0.plusSeconds(60), 10)).hasSize(1);
    }

    /** 6-3 C 검토 N-2: 기록된 version 이 지금보다 커도(카메라 재등록으로 version 이 다시 세어짐) 다시 렌더링한다. */
    @Test
    void aProfileVersionThatWentBackwardsIsDueToo() {
        event("e-1", 2, T0.minusSeconds(10));
        db.sql("insert into camera_profile_versions (camera_id, version) values ('cam-1', 1)").update();
        store.markTextIndexed("e-1", "h", 7, "m", 0, T0);

        assertThat(due(T0, 10)).extracting(Task::needsText).containsExactly(true);
    }

    /** 6-3 E(V15): 다른 템플릿 버전으로 기록된 문장은 다시 텍스트 할 일, 기록하면 현재 버전. */
    @Test
    void sentencesFromAnotherTemplateVersionAreDueAgain() {
        event("e-1", 2, T0.minusSeconds(10));
        store.markTextIndexed("e-1", "h", 0, "m", 0, T0);
        assertThat(row("e-1")).containsEntry("text_render_version", KoreanSentenceRenderer.RENDER_VERSION);
        assertThat(due(T0, 10)).isEmpty();

        db.sql("update event_index set text_render_version = 'ko-0' where event_id = 'e-1'").update();
        assertThat(due(T0, 10)).extracting(Task::needsText).containsExactly(true);
        db.sql("update event_index set text_render_version = null where event_id = 'e-1'").update();   // V15 이전 행
        assertThat(due(T0, 10)).extracting(Task::needsText).containsExactly(true);

        store.markTextIndexed("e-1", "h", 0, "m", 0, T0);
        assertThat(due(T0, 10)).isEmpty();
        store.resetPoint("e-1");
        assertThat(row("e-1")).containsEntry("text_render_version", null);
    }

    /** 리뷰 #4: Qdrant 에서 포인트가 사라졌으면 기록을 비워 upsert 로 다시 만든다(update_vectors 404 무한 backoff 방지). */
    @Test
    void resetPointMakesBothVectorsDueForAFreshUpsert() {
        event("e-1", 2, T0.minusSeconds(10));
        clip("e-1", "keyframes/e-1.jpg");
        store.markTextIndexed("e-1", "hash-1", 3, "e5-small", 0, T0);
        store.markImageIndexed("e-1", "clip-ko", T0);
        tagEdited("e-1");
        recordFailure("e-1", "QdrantNotFound 404", T0.plusSeconds(600));
        store.recordImageFailure("e-1", "QdrantNotFound 404", T0.plusSeconds(600));

        assertThat(store.resetPoint("e-1")).isTrue();

        Task fresh = due(T0, 10).get(0);                                     // backoff 도 풀림
        assertThat(fresh.needsText()).isTrue();
        assertThat(fresh.needsImage()).isTrue();
        assertThat(fresh.pointExists()).isFalse();
        assertThat(fresh.textHash()).isNull();
        assertThat(fresh.attempts()).isZero();
        assertThat(fresh.imageAttempts()).isZero();
        assertThat(fresh.textGeneration()).isEqualTo(1);                           // 세대는 유지
        assertThat(row("e-1")).containsEntry("text_profile_version", null).containsEntry("text_model", null)
                .containsEntry("image_model", null).containsEntry("last_error", null);

        assertThat(store.resetPoint("no-row")).isFalse();
    }

    @Test
    void markingTheSameResultTwiceKeepsOneRow() {
        event("e-1", 2, T0.minusSeconds(10));

        store.markTextIndexed("e-1", "hash-1", 0, "e5-small", 0, T0);
        store.markTextIndexed("e-1", "hash-1", 0, "e5-small", 0, T0);

        assertThat(count()).isEqualTo(1);
        assertThat(due(T0, 10)).isEmpty();
    }

    @Test
    void writesForAVanishedEventAreNoOps() {
        assertThat(store.markTextIndexed("gone", "h", 0, "m", 0, T0)).isFalse();
        assertThat(store.markImageIndexed("gone", "m", T0)).isFalse();
        assertThat(recordFailure("gone", "x", T0)).isFalse();
        assertThat(count()).isZero();
    }

    /** 리뷰 #5: 제어 문자(특히 NUL — Postgres text 에 못 넣어 실패 기록 자체가 깨짐)를 지우고 길이를 자른다. */
    @Test
    void errorsAreStrippedOfControlCharactersAndTruncated() {
        event("e-1", 2, T0.minusSeconds(10));

        assertThat(recordFailure("e-1", "Bad\u0000Request\n422\tx", T0)).isTrue();
        assertThat(row("e-1")).containsEntry("last_error", "Bad Request 422 x");

        recordFailure("e-1", "x".repeat(5000), T0);
        assertThat((String) row("e-1").get("last_error")).hasSize(JdbcEventIndexStore.MAX_ERROR_LENGTH);

        // 자르는 자리가 surrogate pair 한가운데면 반쪽을 남기지 않는다
        String cut = JdbcEventIndexStore.sanitize("x".repeat(JdbcEventIndexStore.MAX_ERROR_LENGTH - 1) + "😀tail");
        assertThat(cut).hasSize(JdbcEventIndexStore.MAX_ERROR_LENGTH - 1).doesNotContain("\uD83D");
    }

    @Test
    void failureNeedsANextAttemptTime() {
        event("e-1", 2, T0.minusSeconds(10));

        assertThatThrownBy(() -> recordFailure("e-1", "x", null)).isInstanceOf(NullPointerException.class);
        assertThat(count()).isZero();
    }

    /** 사용자 결정(최대 5번): 상한에 닿은 이벤트는 due 에서 빠지고, attempts 를 0 으로 되돌리는 쓰기만 다시 살린다. */
    @Test
    void eventsThatReachedTheAttemptCapAreGivenUpUntilReset() {
        event("e-1", 2, T0.minusSeconds(10));
        for (int i = 0; i < 4; i++) {
            recordFailure("e-1", "embedding embed-text failed: HTTP 422", T0);
        }
        assertThat(store.due(T0, 10, 5, true)).extracting(Task::attempts).containsExactly(4);   // 아직 4번

        recordFailure("e-1", "embedding embed-text failed: HTTP 422", T0);
        assertThat(store.due(T0, 10, 5, true)).isEmpty();                                       // 5번 → 포기
        assertThat(store.due(T0, 10, 6, true)).hasSize(1);                                      // 상한은 설정값

        store.resetPoint("e-1");                                                                // 복구 경로 1
        assertThat(store.due(T0, 10, 5, true)).extracting(Task::attempts).containsExactly(0);

        for (int i = 0; i < 5; i++) {
            recordFailure("e-1", "x", T0);
        }
        tagEdited("e-1");                                                                       // 복구 경로 2 (6-3 계약)
        assertThat(store.due(T0, 10, 5, true)).extracting(Task::attempts).containsExactly(0);
    }

    /** 6-1 은 이미지 벡터를 쓰지 않는다 — image 만 남은 이벤트가 매 sweep 배치 자리를 차지하지 않게. */
    @Test
    void textOnlyModeSkipsEventsThatOnlyNeedImages() {
        event("e-text-done", 2, T0.minusSeconds(10));
        clip("e-text-done", "keyframes/e-text-done.jpg");
        store.markTextIndexed("e-text-done", "h", 0, "m", 0, T0);
        event("e-new", 2, T0.minusSeconds(20));
        clip("e-new", "keyframes/e-new.jpg");

        assertThat(store.due(T0, 10, 5, false)).extracting(Task::eventId).containsExactly("e-new");
        assertThat(store.due(T0, 10, 5, true)).extracting(Task::eventId).containsExactly("e-text-done", "e-new");
    }

    /** reviewer S1: 컬렉션을 새로 만들 때 장부 전체를 리셋 — 세대는 유지, 포기한 이벤트도 다시 대상. */
    @Test
    void resetAllClearsEveryRowButKeepsGenerations() {
        event("e-1", 2, T0.minusSeconds(10));
        event("e-2", 2, T0.minusSeconds(20));
        clip("e-1", "keyframes/e-1.jpg");
        store.markTextIndexed("e-1", "h", 3, "m", 0, T0);
        store.markImageIndexed("e-1", "c", T0);
        tagEdited("e-1");
        for (int i = 0; i < 5; i++) {
            recordFailure("e-2", "x", T0.plusSeconds(600));
        }
        store.markImageSkipped("e-1", "decode-failed");

        assertThat(store.resetAll()).isEqualTo(2);

        List<Task> due = due(T0, 10);
        assertThat(due).extracting(Task::eventId).containsExactly("e-1", "e-2");
        assertThat(due).allSatisfy(t -> {
            assertThat(t.needsText()).isTrue();
            assertThat(t.pointExists()).isFalse();
            assertThat(t.attempts()).isZero();
            assertThat(t.imageAttempts()).isZero();
            assertThat(t.textModel()).isNull();
        });
        assertThat(due.get(0).needsImage()).isTrue();                                 // skip 도 풀림
        assertThat(due.get(0).textGeneration()).isEqualTo(1);
    }

    @Test
    void taskCarriesTheModelThatEmbeddedTheText() {
        event("e-1", 2, T0.minusSeconds(10));
        store.markTextIndexed("e-1", "h", 0, "e5-small", 0, T0);
        tagEdited("e-1");

        assertThat(due(T0, 10)).extracting(Task::textModel).containsExactly("e5-small");
    }

    @Test
    void taskCarriesClassAndEpisodeKey() {
        db.sql("""
                        insert into events (event_id, camera_id, type, track_id, class_id, wall_time, raw, payload)
                        values ('e-started', 'cam-1', 1, 1, 16, :w1, '\\x01', '{"phase":"LOITERING_PHASE_STARTED","episode_id":"cam-1-ep7"}'),
                               ('e-old-edge', 'cam-1', 1, 1, 0, :w2, '\\x01', '{"phase":"LOITERING_PHASE_UNSPECIFIED","episode_id":""}'),
                               ('e-fall', 'cam-1', 2, 1, 0, :w3, '\\x01', '{"episode_id":"not-loitering"}')
                        """)
                .param("w1", OffsetDateTime.ofInstant(T0.minusSeconds(1), ZoneOffset.UTC))
                .param("w2", OffsetDateTime.ofInstant(T0.minusSeconds(2), ZoneOffset.UTC))
                .param("w3", OffsetDateTime.ofInstant(T0.minusSeconds(3), ZoneOffset.UTC))
                .update();

        List<Task> due = due(T0, 10);

        assertThat(due).extracting(Task::eventId, Task::classId, Task::episodeKey).containsExactly(
                org.assertj.core.groups.Tuple.tuple("e-started", 16, "cam-1-ep7"),
                org.assertj.core.groups.Tuple.tuple("e-old-edge", 0, "e-old-edge"),    // 구 엣지: episode 없음 → event_id
                org.assertj.core.groups.Tuple.tuple("e-fall", 0, "e-fall"));           // Loitering 만 episode 로 접는다
    }

    /** text·image 둘 다 할 일로, 상한 5 — 기존 테스트의 기본 조회. */
    private List<Task> due(Instant now, int limit) {
        return store.due(now, limit, 5, true);
    }

    /** 6-3 태그 수정(포트 계약): 실제 구현 — text 무효화(hash 포함) + 세대 +1 + 실패 초기화, 행이 없으면 세대 1 로 만든다. */
    private void tagEdited(String eventId) {
        store.tagEdited(eventId);
    }

    // 세대 guard 를 따로 보지 않는 테스트용: 지금 세대(행이 없으면 0)를 넘긴다. 운영 인터페이스에는 guard 없는 오버로드가 없다(재검토 N-1)

    private boolean recordFailure(String eventId, String error, Instant next) {
        return store.recordFailure(eventId, error, next, generation(eventId));
    }

    private boolean giveUpText(String eventId, String error, Instant next) {
        return store.giveUpText(eventId, error, next, generation(eventId));
    }

    private boolean postponeText(String eventId, String error, Instant next) {
        return store.postponeText(eventId, error, next, generation(eventId));
    }

    private long generation(String eventId) {
        return db.sql("select coalesce(max(text_generation), 0) from event_index where event_id = :id")
                .param("id", eventId).query(Long.class).single();
    }

    private void event(String id, int type, Instant wallTime) {
        db.sql("""
                        insert into events (event_id, camera_id, type, track_id, class_id, wall_time, raw)
                        values (:id, 'cam-1', :type, 1, 0, :wall, '\\x01')
                        """)
                .param("id", id)
                .param("type", type)
                .param("wall", OffsetDateTime.ofInstant(wallTime, ZoneOffset.UTC))
                .update();
    }

    private void clip(String eventId, String keyframeKey) {
        db.sql("""
                        insert into clips (event_id, camera_id, object_key, content_type, size_bytes, keyframe_key)
                        values (:id, 'cam-1', :key, 'video/mp4', 1, :keyframe)
                        """)
                .param("id", eventId)
                .param("key", "clips/" + eventId + ".mp4")
                .param("keyframe", keyframeKey, Types.VARCHAR)
                .update();
    }

    private void link(String eventId, String clipEventId, String cameraId) {
        db.sql("insert into clip_event_links (event_id, clip_event_id, camera_id) values (:e, :c, :cam)")
                .param("e", eventId).param("c", clipEventId).param("cam", cameraId).update();
    }

    private Map<String, Object> row(String eventId) {
        return db.sql("select * from event_index where event_id = :id").param("id", eventId).query().singleRow();
    }

    private int count() {
        return db.sql("select count(*) from event_index").query(Integer.class).single();
    }
}
