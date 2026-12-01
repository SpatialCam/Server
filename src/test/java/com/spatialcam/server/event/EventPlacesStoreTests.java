package com.spatialcam.server.event;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;

import com.spatialcam.server.TestcontainersConfiguration;

/**
 * 가구 위치 저장(V14)의 원자성·동시성 — EventStore 를 직접 부른다(9a55fdd 검토 후속). 수신 경로(gRPC)의 수용 규칙은
 * EdgeEventGrpcServiceTests.
 */
@Import(TestcontainersConfiguration.class)
@SpringBootTest(properties = "spring.grpc.server.port=0")
class EventPlacesStoreTests {

    @Autowired
    EventStore store;

    @Autowired
    JdbcClient jdbc;

    /** 계약을 어긴 가구 위치(relation 0 = UNSPECIFIED)는 표의 CHECK 가 막고, 이벤트·대상도 함께 저장되지 않는다. */
    @Test
    void aPlaceViolatingTheTableRulesRollsBackTheWholeEvent() {
        String id = id();
        EventRecord bad = record(id, List.of(new EventRecord.Place(57, null, 0)));

        assertThatThrownBy(() -> store.saveIfAbsent(bad)).isInstanceOf(DataAccessException.class);

        assertThat(count("events", id)).isZero();
        assertThat(count("event_participants", id)).isZero();
        assertThat(count("event_places", id)).isZero();
    }

    /** 상한(4)을 넘긴 목록도 마찬가지 — ordinal 4 가 CHECK 에 걸린다. */
    @Test
    void morePlacesThanTheLimitRollBackTheWholeEvent() {
        String id = id();
        List<EventRecord.Place> five = new ArrayList<>();
        for (int i = 0; i < EventMapper.MAX_PLACES + 1; i++) {
            five.add(new EventRecord.Place(57 + i, null, 1));
        }

        assertThatThrownBy(() -> store.saveIfAbsent(record(id, five))).isInstanceOf(DataAccessException.class);

        assertThat(count("events", id)).isZero();
        assertThat(count("event_places", id)).isZero();
    }

    /** 같은 event_id 를 두 스레드가 동시에 저장 — 하나만 새로 저장하고, 가구 위치는 한 벌만 남는다. */
    @Test
    void concurrentSavesOfTheSameEventStoreOnePlaceSet() throws Exception {
        String id = id();
        EventRecord e = record(id, List.of(new EventRecord.Place(57, new int[] {1, 2, 3, 4}, 1),
                new EventRecord.Place(62, null, 2)));
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch go = new CountDownLatch(1);
        try {
            List<Future<Boolean>> results = new ArrayList<>();
            for (int i = 0; i < 2; i++) {
                results.add(pool.submit(() -> {
                    go.await();
                    return store.saveIfAbsent(e);
                }));
            }
            go.countDown();
            int created = 0;
            for (Future<Boolean> r : results) {
                created += r.get(30, TimeUnit.SECONDS) ? 1 : 0;
            }

            assertThat(created).isEqualTo(1);
            assertThat(count("events", id)).isEqualTo(1);
            assertThat(count("event_places", id)).isEqualTo(2);
            assertThat(count("event_participants", id)).isEqualTo(1);
        } finally {
            pool.shutdownNow();
        }
    }

    private static EventRecord record(String id, List<EventRecord.Place> places) {
        return new EventRecord(id, "cam-places", 2, 7, 0, null, null, null, null, null, false, null,
                Instant.parse("2026-11-24T10:00:00Z"), new byte[] {1}, List.of(), places);
    }

    private int count(String table, String id) {
        return jdbc.sql("select count(*) from " + table + " where event_id = :id").param("id", id)
                .query(Integer.class).single();
    }

    private static String id() {
        return "places-" + UUID.randomUUID();
    }
}
