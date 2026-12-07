package com.spatialcam.server.profile;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.net.ServerSocket;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.dao.TransientDataAccessResourceException;
import org.springframework.jdbc.core.SqlParameterValue;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.core.support.AbstractSqlTypeValue;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import com.spatialcam.edge.event.v1.ProfileChange;
import com.spatialcam.edge.event.v1.ProfileChangesRequest;
import com.spatialcam.edge.event.v1.ProfileChangesResponse;
import com.spatialcam.edge.event.v1.ProfileSyncServiceGrpc;
import com.spatialcam.server.TestcontainersConfiguration;
import com.spatialcam.server.device.DeviceTestCredentials;

import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;

/**
 * ProfileSyncService.GetProfileChanges 계약(proto "프로필 동기화" 절 + 엣지 profile_sync_apply 의 기대). 실제 gRPC(기기 인증) +
 * Postgres. 프로필·감지 행은 SQL 로 직접 만든다 — version·삭제·임베딩 모양을 정확히 고르려고. 임베딩은 합성 벡터.
 */
@SpringBootTest
@Import({TestcontainersConfiguration.class, ProfileSyncTests.FlakyStore.class})
class ProfileSyncTests {

    private static final int GRPC_PORT = freePort();
    private static final String SECRET = "cHJvZmlsZS1zeW5jLXNlY3Jl";
    /** 이 접두어의 카메라는 저장소가 일시 장애를 낸다(UNAVAILABLE 확인용). */
    static final String FLAKY = "cam-flaky-";

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        registry.add("spring.grpc.server.port", () -> GRPC_PORT);
        registry.add("spatialcam.profile.sync-page-bytes", () -> 40_000);   // 크기로 자르는 페이지를 작은 데이터로 시험
    }

    /** 실제 저장소를 감싸 FLAKY 카메라만 일시 장애 — 나머지는 그대로. */
    @TestConfiguration(proxyBeanMethods = false)
    static class FlakyStore {
        @Bean
        @Primary
        ProfileSyncStore flakyProfileSyncStore(JdbcProfileSyncStore real) {
            return (camera, since, max) -> {
                if (camera.startsWith(FLAKY)) {
                    throw new TransientDataAccessResourceException("synthetic outage");
                }
                return real.changes(camera, since, max);
            };
        }
    }

    @Autowired
    JdbcClient jdbc;

    @Autowired
    PasswordEncoder passwordEncoder;

    private String camera;
    private ManagedChannel channel;
    private final Instant t0 = Instant.parse("2026-12-01T10:00:00Z");

    @BeforeEach
    void setUp() {
        camera = "cam-sync-" + UUID.randomUUID().toString().substring(0, 8);
        channel = channel(camera);
    }

    @AfterEach
    void tearDown() throws InterruptedException {
        channel.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
    }

    // ---------------------------------------------------------------- 전체·변경분·reset

    /** since=0 = 삭제를 뺀 현재 상태 전부, version 오름차순. 응답 version = 서버 version(더 큰 tombstone 을 다시 주지 않게). */
    @Test
    void sinceZeroIsTheWholeCurrentStateWithoutTombstones() {
        String a = profile("엄마", 1, false, unit(1));
        profile(null, 3, true, null);                       // 삭제됨(tombstone)
        String c = profile("아빠", 2, false, unit(2));
        version(3);

        ProfileChangesResponse r = ask(0, 0);

        assertThat(r.getChangesList()).extracting(ProfileChange::getVersion).containsExactly(1L, 2L);
        assertThat(r.getChangesList()).extracting(ch -> ch.getUpsert().getProfileId()).containsExactly(a, c);
        assertThat(r.getChanges(0).getUpsert().getDisplayName()).isEqualTo("엄마");
        assertThat(r.getVersion()).isEqualTo(3);
        assertThat(r.getHasMore()).isFalse();
        assertThat(r.getReset()).isFalse();
    }

    /** since>0 = 그 뒤 변경분(삭제는 Remove), 오름차순. 변경이 없으면 version = since. */
    @Test
    void laterRequestsGetChangesIncludingRemovesAndNothingWhenUpToDate() {
        profile("엄마", 1, false, unit(1));
        String gone = profile(null, 2, true, null);
        String renamed = profile("할머니", 3, false, unit(3));
        version(3);

        ProfileChangesResponse r = ask(1, 0);
        assertThat(r.getChangesList()).extracting(ProfileChange::getVersion).containsExactly(2L, 3L);
        assertThat(r.getChanges(0).hasRemove()).isTrue();
        assertThat(r.getChanges(0).getRemove().getProfileId()).isEqualTo(gone);
        assertThat(r.getChanges(1).getUpsert().getProfileId()).isEqualTo(renamed);
        assertThat(r.getVersion()).isEqualTo(3);

        ProfileChangesResponse none = ask(3, 0);
        assertThat(none.getChangesList()).isEmpty();
        assertThat(none.getVersion()).isEqualTo(3);
        assertThat(none.getHasMore()).isFalse();
        assertThat(none.getReset()).isFalse();
    }

    /** 엣지 version 이 서버보다 크면(서버 DB 초기화) reset=true + 전체 현재 상태, 첫 페이지에만. */
    @Test
    void anEdgeAheadOfTheServerGetsAResetWithTheWholeState() {
        String a = profile("엄마", 1, false, unit(1));
        profile(null, 2, true, null);
        String c = profile("아빠", 3, false, unit(3));
        version(3);

        ProfileChangesResponse r = ask(99, 0);
        assertThat(r.getReset()).isTrue();
        assertThat(r.getChangesList()).extracting(ch -> ch.getUpsert().getProfileId()).containsExactly(a, c);
        assertThat(r.getVersion()).isEqualTo(3);

        List<ProfileChangesResponse> pages = drain(99, 1);
        assertThat(pages.get(0).getReset()).isTrue();
        assertThat(pages.subList(1, pages.size())).allSatisfy(p -> assertThat(p.getReset()).isFalse());
        assertThat(upserted(pages)).containsExactlyInAnyOrder(a, c);
    }

    /** 프로필이 없는 카메라(카운터 행도 없음): since=0 → 빈 응답, version 0. */
    @Test
    void aCameraWithoutProfilesAnswersEmpty() {
        ProfileChangesResponse r = ask(0, 0);
        assertThat(r.getChangesList()).isEmpty();
        assertThat(r.getVersion()).isZero();
        assertThat(r.getHasMore()).isFalse();
    }

    // ---------------------------------------------------------------- 페이지

    /**
     * 누락 = 삭제(엣지 sweep): 페이지를 나눠도 현재 프로필이 하나도 빠지지 않는다. has_more 페이지마다 version 이 전진하고,
     * 페이지 사이에 생긴 변경(이름 변경·삭제·새 등록)도 뒤 페이지에서 받는다.
     */
    @Test
    void pagingNeverDropsAProfileAndAlwaysAdvances() {
        List<String> live = new ArrayList<>();
        for (int v = 1; v <= 5; v++) {
            live.add(profile("p" + v, v, false, unit(v)));
        }
        version(5);

        ProfileChangesResponse first = ask(0, 2);
        assertThat(first.getChangesCount()).isEqualTo(2);
        assertThat(first.getHasMore()).isTrue();
        assertThat(first.getVersion()).isEqualTo(2);
        // 페이지 사이: p1 이름 변경(v6), p4 삭제(v7), 새 등록(v8)
        update(live.get(0), "p1-new", 6, false);
        update(live.get(3), null, 7, true);
        String added = profile("new", 8, false, unit(8));
        version(8);

        List<ProfileChangesResponse> rest = drain(first.getVersion(), 2);
        long prev = first.getVersion();
        for (ProfileChangesResponse p : rest) {
            if (p.getHasMore()) {
                assertThat(p.getVersion()).isGreaterThan(prev);
            }
            for (ProfileChange ch : p.getChangesList()) {
                assertThat(ch.getVersion()).isGreaterThan(prev);
            }
            prev = Math.max(prev, p.getVersion());
        }
        List<ProfileChangesResponse> all = new ArrayList<>(List.of(first));
        all.addAll(rest);
        Set<String> state = applied(all);
        assertThat(state).containsExactlyInAnyOrder(live.get(0), live.get(1), live.get(2), live.get(4), added);
        assertThat(rest.get(rest.size() - 1).getVersion()).isEqualTo(8);
    }

    /** 같은 version 의 행이 여럿이어도 페이지 경계에서 갈리지 않는다(갈리면 "version 초과" 로 이어 묻는 다음 페이지가 놓친다). */
    @Test
    void rowsSharingAVersionAreNeverSplitAcrossPages() {
        String a = profile("a", 1, false, unit(1));
        String b = profile("b", 1, false, unit(2));
        String c = profile("c", 2, false, unit(3));
        version(2);

        ProfileChangesResponse first = ask(0, 1);
        assertThat(first.getChangesList()).extracting(ch -> ch.getUpsert().getProfileId()).containsExactlyInAnyOrder(a, b);
        assertThat(first.getHasMore()).isTrue();
        assertThat(first.getVersion()).isEqualTo(1);
        assertThat(upserted(drain(0, 1))).containsExactlyInAnyOrder(a, b, c);
    }

    // ---------------------------------------------------------------- 로컬 unknown 잊게 하기 (V24 unknown_removals)

    /**
     * 이름 없는 후보의 감지 이벤트를 지운 기록은 그 version 자리에 그 로컬 id 의 Remove(rebuild_version 0)로 나간다. since = 0 에도
     * 나가고(프로필이 없는 카메라의 엣지는 version 0 이다), 이미 지나간 엣지에는 다시 나가지 않는다. reset 응답에도 나간다(검토 12-08 —
     * 한 페이지 reset 의 응답 version 이 기록을 지나가 버리지 않게).
     */
    @Test
    void aRemovedLocalUnknownIsSentAsARemoveAtItsVersion() {
        String a = profile("엄마", 1, false, unit(1));
        removal("unknown-7", 2, t0);
        String b = profile("아빠", 3, false, unit(2));
        version(3);

        ProfileChangesResponse later = ask(1, 0);
        assertThat(later.getChangesList()).extracting(ProfileChange::getVersion).containsExactly(2L, 3L);
        assertThat(later.getChanges(0).getRemove().getProfileId()).isEqualTo("unknown-7");
        assertThat(later.getChanges(0).getRemove().getRebuildVersion()).isZero();
        assertThat(later.getChanges(1).getUpsert().getProfileId()).isEqualTo(b);
        assertThat(later.getVersion()).isEqualTo(3);

        ProfileChangesResponse whole = ask(0, 0);
        assertThat(whole.getChangesList()).extracting(ProfileChange::getVersion).containsExactly(1L, 2L, 3L);
        assertThat(whole.getChanges(0).getUpsert().getProfileId()).isEqualTo(a);
        assertThat(whole.getChanges(1).getRemove().getProfileId()).isEqualTo("unknown-7");

        assertThat(ask(2, 0).getChangesList()).extracting(ProfileChange::getVersion).containsExactly(3L);
        ProfileChangesResponse reset = ask(10, 0);
        assertThat(reset.getReset()).isTrue();
        assertThat(reset.getHasMore()).isFalse();
        assertThat(reset.getChangesList()).extracting(ProfileChange::getVersion).containsExactly(1L, 2L, 3L);
        assertThat(reset.getChanges(1).getRemove().getProfileId()).isEqualTo("unknown-7");
        assertThat(reset.getVersion()).isEqualTo(3);
    }

    /**
     * 검토 12-08 nit 1: reset 은 몇 장으로 나뉘어도 같은 결과다 — 첫 페이지(전체 모드)와 이어지는 페이지(변경분 모드) 어디서든 기록이
     * 한 번씩 나온다. since = 0 과도 같다.
     */
    @Test
    void aResetDeliversTheRemovalWhateverThePageSize() {
        String a = profile("엄마", 1, false, unit(1));
        removal("unknown-7", 2, t0);
        String b = profile("아빠", 3, false, unit(2));
        removal("unknown-8", 4, t0);
        version(4);
        List<String> expected = List.of("1 upsert " + a, "2 remove unknown-7", "3 upsert " + b, "4 remove unknown-8");

        for (long since : List.of(10L, 0L)) {
            for (int max : List.of(1, 2, 3, 100)) {
                List<ProfileChangesResponse> pages = drain(since, max);
                assertThat(pages.get(0).getReset()).as("since %d max %d", since, max).isEqualTo(since == 10L);
                assertThat(seen(pages)).as("since %d max %d", since, max).isEqualTo(expected);
                assertThat(pages.get(pages.size() - 1).getVersion()).isEqualTo(4);
            }
        }
    }

    /**
     * 검토 12-08 nit 2: 엣지 로컬 unknown 형식("unknown-…")이 아닌 기록은 내지 않는다 — 기기가 등록된 사람의 id 를 local id 로
     * 보냈어도 그 사람이 엣지에서 지워지지 않게. 페이지 경계·has_more 도 그 기록을 세지 않는다.
     */
    @Test
    void aRemovalOfSomethingThatIsNotALocalUnknownIsNeverSent() {
        String a = profile("엄마", 1, false, unit(1));
        removal(a, 2, t0);
        removal("p-" + UUID.randomUUID(), 3, t0);
        version(3);

        ProfileChangesResponse whole = ask(0, 0);
        assertThat(whole.getChangesList()).singleElement()
                .satisfies(ch -> assertThat(ch.getUpsert().getProfileId()).isEqualTo(a));
        assertThat(ask(1, 0).getChangesList()).isEmpty();
        ProfileChangesResponse one = ask(0, 1);
        assertThat(one.getChangesList()).hasSize(1);
        assertThat(one.getHasMore()).isFalse();
    }

    /** 검토 12-08 nit 4: 다른 카메라에 같은 로컬 id 의 나중 감지가 있어도 이 카메라의 기록은 유효하다(번호는 카메라마다 따로). */
    @Test
    void aLaterDetectionOfTheSameLocalIdOnAnotherCameraDoesNotMatter() {
        profile("기준", 1, false, unit(1));
        removal("unknown-7", 2, t0);
        version(2);
        jdbc.sql("""
                        insert into unknowns (event_id, camera_id, local_id, detected_at, snapshot_status)
                        values (:id, :camera, 'unknown-7', :at, 'absent')
                        """)
                .param("id", "d-" + UUID.randomUUID()).param("camera", "cam-other-" + UUID.randomUUID())
                .param("at", OffsetDateTime.ofInstant(t0.plusSeconds(60), ZoneOffset.UTC), Types.TIMESTAMP_WITH_TIMEZONE)
                .update();

        assertThat(ask(1, 0).getChangesList()).singleElement()
                .satisfies(ch -> assertThat(ch.getRemove().getProfileId()).isEqualTo("unknown-7"));
    }

    /** 페이지들의 변경을 "version upsert|remove id" 로. */
    private static List<String> seen(List<ProfileChangesResponse> pages) {
        List<String> seen = new ArrayList<>();
        pages.forEach(p -> p.getChangesList().forEach(ch -> seen.add(ch.getVersion()
                + (ch.hasUpsert() ? " upsert " + ch.getUpsert().getProfileId() : " remove " + ch.getRemove().getProfileId()))));
        return seen;
    }

    /** 프로필을 등록한 적 없는 카메라: 엣지는 version 0 으로 묻는다 — 기록이 전달되고 그 뒤로는 다시 오지 않는다. */
    @Test
    void aCameraWithoutProfilesStillDeliversTheRemoval() {
        removal("unknown-1", 1, t0);
        version(1);

        ProfileChangesResponse first = ask(0, 0);
        assertThat(first.getChangesList()).singleElement()
                .satisfies(ch -> assertThat(ch.getRemove().getProfileId()).isEqualTo("unknown-1"));
        assertThat(first.getVersion()).isEqualTo(1);
        assertThat(first.getReset()).isFalse();
        assertThat(ask(1, 0).getChangesList()).isEmpty();
    }

    /**
     * 페이지 경계는 프로필 행과 기록을 합친 version 순서로 센다: 한 장씩 받아도 빠지는 것 없이 version 순으로 전진하고, 다시 만들기
     * 쌍은 기록과 섞여도 한 페이지에 붙어 있다.
     */
    @Test
    void pagesInterleaveProfilesAndRemovalsInVersionOrder() {
        String base = profile("기준", 1, false, unit(1));
        String p2 = profile("p2", 2, false, unit(2));
        removal("unknown-3", 3, t0);
        String p4 = profile("p4", 4, false, unit(4));
        rebuild(p4, 4);
        removal("unknown-5", 5, t0);
        removal("unknown-6", 6, t0);
        String p7 = profile("p7", 7, false, unit(7));
        version(7);

        // 한 장에 하나씩: 페이지마다 version 묶음이 정확히 하나 — 경계(CUTOFF)가 기록을 세지 않으면 기록이 다음 프로필과 한 장에 붙는다
        for (ProfileChangesResponse page : drain(1, 1)) {
            assertThat(page.getChangesList().stream().map(ProfileChange::getVersion).distinct().count())
                    .as("one version group per page: %s", seen(List.of(page))).isEqualTo(1);
        }
        // since = 0(전체 모드로 시작)에서 여러 장으로 받아도 같은 순서, 기록이 섞여 나온다(검토 12-08 nit 4)
        for (int max : List.of(1, 2, 3)) {
            assertThat(seen(drain(0, max))).as("since 0 max %d", max).containsExactly("1 upsert " + base, "2 upsert " + p2,
                    "3 remove unknown-3", "4 remove " + p4, "4 upsert " + p4, "5 remove unknown-5", "6 remove unknown-6",
                    "7 upsert " + p7);
        }

        for (int max : List.of(1, 2, 3)) {
            List<ProfileChangesResponse> pages = drain(1, max);
            List<String> seen = new ArrayList<>();
            long prev = 1;
            for (ProfileChangesResponse page : pages) {
                for (ProfileChange ch : page.getChangesList()) {
                    assertThat(ch.getVersion()).as("max %d", max).isGreaterThanOrEqualTo(prev);
                    prev = ch.getVersion();
                    seen.add(ch.getVersion() + (ch.hasUpsert() ? " upsert " + ch.getUpsert().getProfileId()
                            : " remove " + ch.getRemove().getProfileId()));
                }
                if (page.getHasMore()) {
                    assertThat(page.getVersion()).as("a page ends on the version of its last change (max %d)", max)
                            .isEqualTo(prev);
                }
            }
            assertThat(seen).as("max %d", max).containsExactly("2 upsert " + p2, "3 remove unknown-3", "4 remove " + p4,
                    "4 upsert " + p4, "5 remove unknown-5", "6 remove unknown-6", "7 upsert " + p7);
            assertThat(pages.get(pages.size() - 1).getVersion()).isEqualTo(7);
            // 다시 만들기 쌍은 한 페이지에
            assertThat(pages).filteredOn(pg -> pg.getChangesList().stream().anyMatch(ch -> ch.getVersion() == 4))
                    .singleElement().satisfies(pg -> assertThat(pg.getChangesList().stream()
                            .filter(ch -> ch.getVersion() == 4).count()).isEqualTo(2));
        }
        // 마지막 변경이 기록일 때도 has_more 가 맞다
        removal("unknown-8", 8, t0);
        version(8);
        ProfileChangesResponse one = ask(7, 1);
        assertThat(one.getChangesList()).singleElement()
                .satisfies(ch -> assertThat(ch.getRemove().getProfileId()).isEqualTo("unknown-8"));
        assertThat(one.getHasMore()).isFalse();
        ProfileChangesResponse beforeLast = ask(6, 1);
        assertThat(beforeLast.getChangesList()).singleElement().satisfies(ch -> assertThat(ch.hasUpsert()).isTrue());
        assertThat(beforeLast.getHasMore()).as("the removal at v8 is still to come").isTrue();
    }

    /**
     * 번호 재사용: 지운 감지보다 나중에 같은 로컬 id 의 감지가 있으면 그 번호는 이미 다른 사람이다 — Remove 를 내지 않는다(내면 엣지가
     * 그 사람의 unknown 을 지운다). 다른 카메라의 기록도 내지 않는다.
     */
    @Test
    void aRemovalIsNotSentOnceTheLocalIdBelongsToALaterDetectionOrAnotherCamera() {
        profile("기준", 1, false, unit(1));
        removal("unknown-7", 2, t0);
        removal("unknown-9", 3, t0);
        detection("unknown-7", t0.plusSeconds(60), null);          // 크래시 뒤 같은 번호가 새 사람에게
        detection("unknown-9", t0.minusSeconds(60), null);         // 지운 것보다 예전 감지 — 상관없다
        jdbc.sql("""
                        insert into unknown_removals (camera_id, version, local_id, event_id, detected_at)
                        values ('cam-other', 2, 'unknown-1', 'x', now())
                        on conflict do nothing
                        """).update();
        version(3);

        ProfileChangesResponse r = ask(1, 0);

        assertThat(r.getChangesList()).singleElement()
                .satisfies(ch -> assertThat(ch.getRemove().getProfileId()).isEqualTo("unknown-9"));
        assertThat(r.getVersion()).isEqualTo(3);
        assertThat(r.getHasMore()).isFalse();
        // 내지 않는 기록만 남았을 때: 변경 없음, has_more 아님
        ProfileChangesResponse none = ask(3, 1);
        assertThat(none.getChangesList()).isEmpty();
        assertThat(ask(1, 1).getChangesList()).singleElement().satisfies(ch -> assertThat(ch.getVersion()).isEqualTo(3));
        assertThat(ask(1, 1).getHasMore()).isFalse();
    }

    /** 잊을 로컬 unknown 기록(지운 감지는 그 시각의 것). */
    private void removal(String localId, long version, Instant detectedAt) {
        jdbc.sql("""
                        insert into unknown_removals (camera_id, version, local_id, event_id, detected_at)
                        values (:camera, :version, :local, :event, :at)
                        """)
                .param("camera", camera).param("version", version).param("local", localId)
                .param("event", "gone-" + UUID.randomUUID())
                .param("at", OffsetDateTime.ofInstant(detectedAt, ZoneOffset.UTC), Types.TIMESTAMP_WITH_TIMEZONE).update();
    }

    // ---------------------------------------------------------------- 다시 만들기 쌍 (R2, V19 rebuild_version)

    /**
     * 후보를 뺀 프로필(rebuild_version 이 since 보다 큼)은 같은 version 으로 Remove 다음 Upsert — 엣지가 지우고 남은 후보로 새로 만든다.
     * 뺀 뒤에 이름이 또 바뀌어(version 이 더 커져도) 아직 다시 만들지 않은 엣지에는 쌍이 간다.
     */
    @Test
    void aRebuiltProfileComesAsRemoveThenUpsertAtOneVersion() {
        String plain = profile("엄마", 2, false, unit(1));
        String rebuilt = profile("아빠", 4, false, unit(2));
        rebuild(rebuilt, 3);
        version(4);

        ProfileChangesResponse r = ask(1, 0);

        assertThat(r.getChangesList()).extracting(ProfileChange::getVersion).containsExactly(2L, 4L, 4L);
        assertThat(r.getChanges(0).getUpsert().getProfileId()).isEqualTo(plain);
        assertThat(r.getChanges(1).hasRemove()).isTrue();
        assertThat(r.getChanges(1).getRemove().getProfileId()).isEqualTo(rebuilt);
        assertThat(r.getChanges(2).getUpsert().getProfileId()).isEqualTo(rebuilt);
        assertThat(r.getChanges(2).getUpsert().getEmbeddingCount()).isEqualTo(512);
        assertThat(applied(List.of(r))).containsExactly(plain, rebuilt);
        assertThat(r.getVersion()).isEqualTo(4);
    }

    /**
     * 독립 검토 S1: 다시 만들 프로필에 엣지가 쓸 벡터가 하나도 없으면(대표·하위 대표 모두) Remove 를 붙이지 않는다 — Remove 만 적용돼
     * 엣지에서 사람이 사라지는 것보다, 뺀 후보의 벡터가 남는 쪽이 낫다(WARN 로그).
     */
    @Test
    void aRebuildWithoutAnyUsableVectorIsSentAsAPlainUpsert() {
        String broken = profile("아빠", 4, false, new float[128]);
        rebuild(broken, 3);
        version(4);

        ProfileChangesResponse r = ask(1, 0);

        assertThat(r.getChangesList()).hasSize(1);
        com.spatialcam.edge.event.v1.ProfileUpsert u = r.getChanges(0).getUpsert();
        assertThat(u.getProfileId()).isEqualTo(broken);
        assertThat(u.getRebuildVersion()).isEqualTo(3);     // 새 엣지는 비교하지만 서버 벡터가 없어 적용 A 로 후퇴
        assertThat(u.getEmbeddingList()).isEmpty();
        assertThat(u.getSubEmbeddingsList()).isEmpty();
    }

    /** 쌍은 sub_embeddings 를 모르는 옛 엣지용 — embedding 을 못 쓰면 sub 가 있어도 Remove 를 붙이지 않는다(검토 S3). */
    @Test
    void aRebuildWithOnlySubVectorsIsSentWithoutAPair() {
        String broken = profile("아빠", 4, false, new float[128]);
        detectionWith(broken, Instant.parse("2026-12-04T10:00:00Z"), unit(5), "s1");
        rebuild(broken, 3);
        version(4);

        ProfileChangesResponse r = ask(1, 0);

        assertThat(r.getChangesList()).hasSize(1);
        assertThat(r.getChanges(0).getUpsert().getSubEmbeddingsCount()).isEqualTo(1);
    }

    /**
     * proto 8fd06d1: 모든 Upsert 에 rebuild_version(다시 만든 적 없으면 0) — 새 엣지는 저장값과 다르면 다시 만든다. 쌍의 Remove 에는
     * 같은 값(> 0)을 실어 새 엣지가 무시하게 하고, 진짜 삭제는 다시 만든 적이 있어도 0.
     */
    @Test
    void everyUpsertCarriesItsRebuildVersionAndOnlyPairRemovesAreMarked() {
        String plain = profile("엄마", 1, false, unit(1));
        String rebuilt = profile("아빠", 3, false, unit(2));
        rebuild(rebuilt, 3);
        String gone = profile("할머니", 2, false, unit(3));
        rebuild(gone, 2);
        update(gone, null, 4, true);
        version(4);

        ProfileChangesResponse r = ask(0, 0);
        assertThat(upsert(r, plain).getRebuildVersion()).isZero();
        assertThat(r.getChangesList()).filteredOn(ProfileChange::hasRemove).singleElement()
                .satisfies(ch -> assertThat(ch.getRemove().getRebuildVersion()).isEqualTo(3));   // 쌍의 Remove
        com.spatialcam.edge.event.v1.ProfileUpsert u = r.getChangesList().stream()
                .filter(ch -> ch.hasUpsert() && ch.getUpsert().getProfileId().equals(rebuilt)).findFirst()
                .orElseThrow().getUpsert();
        assertThat(u.getRebuildVersion()).isEqualTo(3);
        assertThat(ProfileSyncGrpcService.usableEmbedding(toArray(u.getEmbeddingList()))).isTrue();

        ProfileChangesResponse delta = ask(1, 0);   // 진짜 삭제(tombstone) — 다시 만든 적이 있어도 0
        assertThat(delta.getChangesList()).filteredOn(ch -> ch.hasRemove() && ch.getRemove().getProfileId().equals(gone))
                .singleElement().satisfies(ch -> assertThat(ch.getRemove().getRebuildVersion()).isZero());
        update(rebuilt, "아버지", 5, false);           // 다시 만든 뒤 이름 변경 → since 3 에는 쌍이 아닌 Upsert
        version(5);
        ProfileChangesResponse past = ask(3, 0);
        assertThat(past.getChangesList()).filteredOn(ch -> ch.hasRemove() && ch.getRemove().getProfileId().equals(rebuilt))
                .isEmpty();
        assertThat(upsert(past, rebuilt).getRebuildVersion()).isEqualTo(3);
    }

    /** 이미 다시 만든 엣지(since ≥ rebuild_version)에는 평소처럼 Upsert 만 — 다시 만들 때마다 엣지가 쌓은 관측을 잃으므로. */
    @Test
    void anEdgePastTheRebuildGetsOnlyTheUpsert() {
        String rebuilt = profile("아빠", 5, false, unit(2));
        rebuild(rebuilt, 3);
        version(5);

        ProfileChangesResponse r = ask(3, 0);

        assertThat(r.getChangesList()).hasSize(1);
        assertThat(r.getChanges(0).getUpsert().getProfileId()).isEqualTo(rebuilt);
    }

    /**
     * 전체 모드(since = 0, reset)에도 쌍을 낸다(사용자 결정 12-04): 엣지는 서버 DB 초기화가 아니어도(version 역행·재동기화·재설치)
     * since = 0 으로 묻는다 — 쌍이 없으면 이미 p 를 가진 엣지에 뺀 후보의 벡터가 남는다. 뺀 적 없는 프로필은 Upsert 하나.
     */
    @Test
    void theWholeStateCarriesRebuildPairsToo() {
        String plain = profile("엄마", 2, false, unit(1));
        String rebuilt = profile("아빠", 4, false, unit(2));
        rebuild(rebuilt, 3);
        version(4);

        for (ProfileChangesResponse r : List.of(ask(0, 0), ask(9, 0))) {
            assertThat(r.getChangesList()).hasSize(3);
            assertThat(r.getChanges(0).getUpsert().getProfileId()).isEqualTo(plain);
            assertThat(r.getChanges(1).getRemove().getProfileId()).isEqualTo(rebuilt);
            assertThat(r.getChanges(2).getUpsert().getProfileId()).isEqualTo(rebuilt);
            assertThat(r.getChanges(1).getVersion()).isEqualTo(r.getChanges(2).getVersion()).isEqualTo(4);
        }
        assertThat(ask(9, 0).getReset()).isTrue();
    }

    /** 지워진 프로필은 rebuild_version 이 남아 있어도 Remove 하나뿐. */
    @Test
    void aDeletedProfileIsASingleRemoveEvenAfterARebuild() {
        String gone = profile("아빠", 4, false, unit(2));
        rebuild(gone, 3);
        update(gone, null, 5, true);
        version(5);

        ProfileChangesResponse r = ask(1, 0);

        assertThat(r.getChangesList()).hasSize(1);
        assertThat(r.getChanges(0).getRemove().getProfileId()).isEqualTo(gone);
    }

    /** 쌍은 같은 version 이라 페이지 경계에서 갈리지 않는다 — 상한 1 이어도 두 건이 함께, 다음 페이지가 이어진다. */
    @Test
    void aRebuildPairIsNeverSplitAcrossPages() {
        String rebuilt = profile("아빠", 2, false, unit(2));
        rebuild(rebuilt, 2);
        String later = profile("엄마", 3, false, unit(1));
        version(3);

        ProfileChangesResponse first = ask(1, 1);
        assertThat(first.getChangesList()).hasSize(2);
        assertThat(first.getChanges(0).hasRemove()).isTrue();
        assertThat(first.getChanges(1).getUpsert().getProfileId()).isEqualTo(rebuilt);
        assertThat(first.getHasMore()).isTrue();
        assertThat(first.getVersion()).isEqualTo(2);
        assertThat(applied(drain(1, 1))).containsExactly(rebuilt, later);
    }

    // ---------------------------------------------------------------- 하위 대표 벡터 (proto ProfileUpsert.sub_embeddings)

    /**
     * 묶인 후보 하나에 하나, 감지 시각 최근부터(같으면 event_id 내림차순), 엣지가 못 쓰는 벡터(차원·norm·유한)는 건너뛰고 앞에서 8개.
     * 뺀 후보(미할당)·다른 사람의 후보는 들어가지 않는다.
     */
    @Test
    void subEmbeddingsAreTheNewestUsableCandidatesUpToEight() {
        String p = profile("아빠", 1, false, unit(0));
        version(1);
        Instant t = t0;
        List<Integer> expected = new ArrayList<>();
        for (int i = 1; i <= 10; i++) {
            detectionWith(p, t.plusSeconds(i), unit(i), "e-" + i);
            if (i >= 3) {
                expected.add(0, i);   // 최근 8개 = 10..3
            }
        }
        float[] tooLong = unit(20);
        tooLong[21] = 0.9f;                                                   // norm² 1.81 → 못 씀
        detectionWith(p, t.plusSeconds(11), tooLong, "e-11");
        detectionWith(p, t.plusSeconds(12), new float[128], "e-12");         // 차원 → 못 씀
        detectionWith(null, t.plusSeconds(13), unit(30), "e-13");            // 미할당(뺀 후보)
        String other = profile("엄마", 2, false, unit(40));
        detectionWith(other, t.plusSeconds(14), unit(41), "e-14");
        version(2);

        com.spatialcam.edge.event.v1.ProfileUpsert u = upsert(ask(0, 0), p);

        assertThat(u.getSubEmbeddingsList()).hasSize(8);
        assertThat(u.getSubEmbeddingsList()).extracting(v -> axis(v.getValuesList())).containsExactlyElementsOf(expected);
        assertThat(u.getEmbeddingCount()).isEqualTo(512);                                  // 평균(필드 4)은 그대로
        assertThat(upsert(ask(0, 0), other).getSubEmbeddingsList()).extracting(v -> axis(v.getValuesList()))
                .containsExactly(41);
    }

    /** 같은 감지 시각이면 event_id 내림차순. 쓸 수 있는 후보가 없으면 빈 목록(엣지는 embedding 으로 후퇴). */
    @Test
    void subEmbeddingTiesFollowTheEventIdAndMayBeEmpty() {
        String p = profile("아빠", 1, false, unit(0));
        String empty = profile("엄마", 2, false, unit(9));
        version(2);
        detectionWith(p, t0, unit(1), "e-a");
        detectionWith(p, t0, unit(2), "e-b");
        detectionWith(empty, t0, new float[512], "e-c");                     // norm 0 → 못 씀

        ProfileChangesResponse r = ask(0, 0);
        assertThat(upsert(r, p).getSubEmbeddingsList()).extracting(v -> axis(v.getValuesList())).containsExactly(2, 1);
        assertThat(upsert(r, empty).getSubEmbeddingsCount()).isZero();
        assertThat(upsert(r, empty).getEmbeddingCount()).isEqualTo(512);
    }

    // ---------------------------------------------------------------- 응답 크기 (이 시험 클래스는 예산 40 000 B)

    /**
     * 크기 예산에서 자른다: 하위 대표 8개짜리 Upsert(≈ 18 KB)는 한 페이지에 2개. 다시 만들기 쌍은 갈리지 않고, 이어 받으면 전부 온다.
     */
    @Test
    void pagesAreCutByBytesWithoutSplittingAPair() {
        List<String> ids = new ArrayList<>();
        for (int v = 1; v <= 5; v++) {
            String p = profile("p" + v, v, false, unit(v));
            for (int k = 0; k < 8; k++) {
                detectionWith(p, t0.plusSeconds(v * 10L + k), unit(100 + v * 10 + k), "e-" + v + "-" + k);
            }
            ids.add(p);
        }
        rebuild(ids.get(1), 2);
        version(5);

        ProfileChangesResponse first = ask(1, 0);
        assertThat(first.getHasMore()).isTrue();
        assertThat(first.getSerializedSize()).isLessThan(60_000);
        assertThat(first.getChangesList()).extracting(ProfileChange::getVersion).containsExactly(2L, 2L, 3L);
        assertThat(first.getChanges(0).hasRemove()).isTrue();
        assertThat(first.getVersion()).isEqualTo(3);

        List<ProfileChangesResponse> pages = drain(0, 0);
        assertThat(pages.size()).isGreaterThan(2);
        assertThat(applied(pages)).containsExactlyElementsOf(ids);
        assertThat(pages.get(pages.size() - 1).getVersion()).isEqualTo(5);
    }

    /** 첫 version 묶음은 예산을 넘어도 싣는다 — 안 그러면 페이지가 전진하지 못한다. */
    @Test
    void theFirstVersionIsSentEvenAboveTheBudget() {
        List<float[]> subs = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            subs.add(unit(i));
        }
        ProfileSyncStore.Change big = new ProfileSyncStore.Change(1, "p", false, "x", List.of(), unit(0), subs, 0);
        ProfileSyncStore.Change next = new ProfileSyncStore.Change(2, "q", false, "y", List.of(), unit(1), List.of(), 0);

        assertThat(JdbcProfileSyncStore.withinBytes(List.of(big, next), 1_000)).containsExactly(big);
        assertThat(JdbcProfileSyncStore.withinBytes(List.of(big, next), 1_000_000)).containsExactly(big, next);
    }

    // ---------------------------------------------------------------- 내용

    /**
     * merged_from(as-of): 그 로컬 id 의 최신 감지가 이 프로필인 것만. unknown-2 는 크래시 뒤 다른 사람에게 다시 붙었다(나중 감지가
     * 미할당) → 내지 않는다. unknown-3 의 최신 감지는 다른 프로필 → 그쪽에만.
     */
    @Test
    void mergedFromListsOnlyLocalIdsWhoseLatestDetectionIsThisProfile() {
        String mom = profile("엄마", 1, false, unit(1));
        String dad = profile("아빠", 2, false, unit(2));
        version(2);
        detection("unknown-1", t0, mom);
        detection("unknown-2", t0, mom);
        detection("unknown-2", t0.plusSeconds(600), null);      // 번호 재사용 — 아직 미할당
        detection("unknown-3", t0, mom);
        detection("unknown-3", t0.plusSeconds(900), dad);       // 재사용된 번호가 아빠로 등록됨

        ProfileChangesResponse r = ask(0, 0);
        assertThat(upsert(r, mom).getMergedFromList()).containsExactly("unknown-1");
        assertThat(upsert(r, dad).getMergedFromList()).containsExactly("unknown-3");
    }

    /** 임베딩은 엣지가 쓰는 조건(512-d, 유한, norm² 0.81–1.21)일 때만 싣는다. */
    @Test
    void onlyUsableEmbeddingsAreSent() {
        String ok = profile("ok", 1, false, unit(1));
        String shortDim = profile("short", 2, false, new float[128]);
        float[] big = unit(3);
        for (int i = 0; i < big.length; i++) {
            big[i] *= 2;                                           // norm² = 4
        }
        String notUnit = profile("big", 3, false, big);
        String none = profile("none", 4, false, null);
        version(4);

        ProfileChangesResponse r = ask(0, 0);
        assertThat(upsert(r, ok).getEmbeddingCount()).isEqualTo(512);
        assertThat(upsert(r, shortDim).getEmbeddingCount()).isZero();
        assertThat(upsert(r, notUnit).getEmbeddingCount()).isZero();
        assertThat(upsert(r, none).getEmbeddingCount()).isZero();
        assertThat(ProfileSyncGrpcService.usableEmbedding(unit(5))).isTrue();
    }

    /** 다른 카메라의 프로필은 섞이지 않는다. */
    @Test
    void anotherCamerasProfilesAreNotListed() {
        String mine = profile("mine", 1, false, unit(1));
        jdbc.sql("insert into profiles (profile_id, camera_id, name, version) values (:id, 'cam-other-x', 'x', 1)")
                .param("id", "p-" + UUID.randomUUID()).update();
        version(1);

        assertThat(ask(0, 0).getChangesList()).extracting(ch -> ch.getUpsert().getProfileId()).containsExactly(mine);
    }

    // ---------------------------------------------------------------- 상태 코드

    @Test
    void invalidRequestsAreRejected() {
        assertCode(() -> stub().getProfileChanges(ProfileChangesRequest.newBuilder().setCameraId(" ").build()),
                Status.Code.INVALID_ARGUMENT);
        assertCode(() -> stub().getProfileChanges(ProfileChangesRequest.newBuilder().setCameraId(camera)
                .setSinceVersion(-1).build()), Status.Code.INVALID_ARGUMENT);
        assertCode(() -> stub().getProfileChanges(ProfileChangesRequest.newBuilder().setCameraId("cam-someone-else")
                .build()), Status.Code.PERMISSION_DENIED);
    }

    @Test
    void aTransientStorageFailureIsUnavailable() throws InterruptedException {
        String flaky = FLAKY + UUID.randomUUID().toString().substring(0, 8);
        ManagedChannel ch = channel(flaky);
        try {
            assertCode(() -> ProfileSyncServiceGrpc.newBlockingStub(ch).withDeadlineAfter(10, TimeUnit.SECONDS)
                    .getProfileChanges(ProfileChangesRequest.newBuilder().setCameraId(flaky).build()),
                    Status.Code.UNAVAILABLE);
        } finally {
            ch.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
        }
    }

    @Test
    void pageSizeDefaultsAndIsCapped() {
        assertThat(ProfileSyncGrpcService.pageSize(0)).isEqualTo(ProfileSyncGrpcService.DEFAULT_MAX_CHANGES);
        assertThat(ProfileSyncGrpcService.pageSize(7)).isEqualTo(7);
        assertThat(ProfileSyncGrpcService.pageSize(100_000)).isEqualTo(ProfileSyncGrpcService.MAX_CHANGES_LIMIT);
    }

    // ---------------------------------------------------------------- helpers

    private ManagedChannel channel(String cameraId) {
        DeviceTestCredentials.provision(jdbc, passwordEncoder, cameraId, SECRET);
        return ManagedChannelBuilder.forAddress("127.0.0.1", GRPC_PORT).usePlaintext()
                .intercept(DeviceTestCredentials.attach(cameraId, SECRET)).build();
    }

    private ProfileSyncServiceGrpc.ProfileSyncServiceBlockingStub stub() {
        return ProfileSyncServiceGrpc.newBlockingStub(channel).withDeadlineAfter(10, TimeUnit.SECONDS);
    }

    private ProfileChangesResponse ask(long since, int max) {
        return stub().getProfileChanges(ProfileChangesRequest.newBuilder().setCameraId(camera)
                .setSinceVersion(since).setMaxChanges(max).build());
    }

    /** 엣지처럼 has_more 동안 반환 version 으로 이어 묻는다. 무한 반복 방지 상한. */
    private List<ProfileChangesResponse> drain(long since, int max) {
        List<ProfileChangesResponse> pages = new ArrayList<>();
        long next = since;
        for (int i = 0; i < 50; i++) {
            ProfileChangesResponse p = ask(next, max);
            pages.add(p);
            if (!p.getHasMore()) {
                return pages;
            }
            next = p.getVersion();
        }
        throw new AssertionError("has_more never ended");
    }

    private static Set<String> upserted(List<ProfileChangesResponse> pages) {
        Set<String> ids = new LinkedHashSet<>();
        pages.forEach(p -> p.getChangesList().stream().filter(ProfileChange::hasUpsert)
                .forEach(ch -> ids.add(ch.getUpsert().getProfileId())));
        return ids;
    }

    /** 엣지 적용을 흉내: upsert 는 넣고 remove 는 뺀다(순서대로). */
    private static Set<String> applied(List<ProfileChangesResponse> pages) {
        Set<String> ids = new LinkedHashSet<>();
        pages.forEach(p -> p.getChangesList().forEach(ch -> {
            if (ch.hasUpsert()) {
                ids.add(ch.getUpsert().getProfileId());
            } else {
                ids.remove(ch.getRemove().getProfileId());
            }
        }));
        return ids;
    }

    private static com.spatialcam.edge.event.v1.ProfileUpsert upsert(ProfileChangesResponse r, String profileId) {
        return r.getChangesList().stream().filter(ch -> ch.getUpsert().getProfileId().equals(profileId)).findFirst()
                .orElseThrow().getUpsert();
    }

    private String profile(String name, long version, boolean deleted, float[] embedding) {
        String id = "p-" + UUID.randomUUID();
        jdbc.sql("""
                        insert into profiles (profile_id, camera_id, name, embedding, version, deleted)
                        values (:id, :camera, :name, :embedding, :version, :deleted)
                        """)
                .param("id", id).param("camera", camera).param("name", name, Types.VARCHAR)
                .param("embedding", realArray(embedding)).param("version", version).param("deleted", deleted)
                .update();
        return id;
    }

    private void update(String profileId, String name, long version, boolean deleted) {
        jdbc.sql("update profiles set name = :name, version = :version, deleted = :deleted where profile_id = :id")
                .param("name", name, Types.VARCHAR).param("version", version).param("deleted", deleted)
                .param("id", profileId).update();
    }

    /** 임베딩이 있는 감지(후보) — 하위 대표 벡터 시험용. profileId null = 미할당. */
    private void detectionWith(String profileId, Instant at, float[] embedding, String eventSuffix) {
        jdbc.sql("""
                        insert into unknowns (event_id, camera_id, local_id, detected_at, profile_id, embedding, snapshot_status)
                        values (:id, :camera, :local, :at, :profile, :embedding, 'absent')
                        """)
                .param("id", camera + "-" + eventSuffix).param("camera", camera).param("local", "unknown-" + eventSuffix)
                .param("at", OffsetDateTime.ofInstant(at, ZoneOffset.UTC), Types.TIMESTAMP_WITH_TIMEZONE)
                .param("profile", profileId, Types.VARCHAR).param("embedding", realArray(embedding)).update();
    }

    private static float[] toArray(List<Float> values) {
        float[] a = new float[values.size()];
        for (int i = 0; i < a.length; i++) {
            a[i] = values.get(i);
        }
        return a;
    }

    /** unit(seed) 가 1 인 축. */
    private static int axis(List<Float> values) {
        for (int i = 0; i < values.size(); i++) {
            if (values.get(i) == 1f) {
                return i;
            }
        }
        return -1;
    }

    private void rebuild(String profileId, long rebuildVersion) {
        jdbc.sql("update profiles set rebuild_version = :v where profile_id = :id")
                .param("v", rebuildVersion).param("id", profileId).update();
    }

    private void version(long v) {
        jdbc.sql("""
                        insert into camera_profile_versions (camera_id, version) values (:camera, :v)
                        on conflict (camera_id) do update set version = excluded.version
                        """)
                .param("camera", camera).param("v", v).update();
    }

    private void detection(String localId, Instant at, String profileId) {
        jdbc.sql("""
                        insert into unknowns (event_id, camera_id, local_id, detected_at, profile_id, snapshot_status)
                        values (:id, :camera, :local, :at, :profile, 'absent')
                        """)
                .param("id", "d-" + UUID.randomUUID()).param("camera", camera).param("local", localId)
                .param("at", OffsetDateTime.ofInstant(at, ZoneOffset.UTC), Types.TIMESTAMP_WITH_TIMEZONE)
                .param("profile", profileId, Types.VARCHAR).update();
    }

    /** 합성 단위 벡터(512-d) — 시드마다 다른 축. */
    private static float[] unit(int seed) {
        float[] v = new float[512];
        v[seed % 512] = 1f;
        return v;
    }

    private static SqlParameterValue realArray(float[] values) {
        if (values == null) {
            return new SqlParameterValue(Types.ARRAY, null);
        }
        Float[] boxed = new Float[values.length];
        for (int i = 0; i < values.length; i++) {
            boxed[i] = values[i];
        }
        return new SqlParameterValue(Types.ARRAY, new AbstractSqlTypeValue() {
            @Override
            protected Object createTypeValue(Connection con, int sqlType, String typeName) throws SQLException {
                return con.createArrayOf("float4", boxed);
            }
        });
    }

    private interface Call {
        Object run();
    }

    private static void assertCode(Call call, Status.Code code) {
        assertThatThrownBy(call::run).isInstanceOf(StatusRuntimeException.class)
                .satisfies(e -> assertThat(Status.fromThrowable(e).getCode()).isEqualTo(code));
    }

    private static int freePort() {
        try (ServerSocket s = new ServerSocket(0)) {
            return s.getLocalPort();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }
}
