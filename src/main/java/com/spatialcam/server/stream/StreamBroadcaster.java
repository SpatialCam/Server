package com.spatialcam.server.stream;

import java.util.Arrays;
import java.util.List;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import com.spatialcam.server.auth.CredentialsChanged;
import com.spatialcam.server.camera.CameraService;
import com.spatialcam.server.clip.ClipStored;
import com.spatialcam.server.event.EventFeedService;
import com.spatialcam.server.event.EventFeedStore;
import com.spatialcam.server.event.EventRecorded;
import com.spatialcam.server.event.EventTagEdited;
import com.spatialcam.server.profile.ProfileChanged;
import com.spatialcam.server.unknown.UnknownEvents;

/**
 * 도메인 이벤트 → SSE 신호 (unknown.created / unknown.updated / profile.changed / event.created / event.updated). 신호는 그 카메라 <b>주인의 연결에만</b> 간다 (다중 사용자 격리, 4d-1c 와 같은 규칙).
 * 주인 없는 카메라(출고 전)의 신호는 아무에게도 가지 않는다.
 *
 * <p><b>커밋 후에만</b>: {@code @TransactionalEventListener(AFTER_COMMIT)} — 프로필 변경은 트랜잭션 안에서 발행되므로
 * 롤백되면 신호도 사라진다(유령 알림 방지). Unknown 수신·스냅샷 경로는 트랜잭션이 없고 행이 이미 auto-commit 됐으므로
 * {@code fallbackExecution = true} 로 즉시 받는다 — 이걸 빼면 트랜잭션 밖에서 발행된 이벤트는 조용히 버려진다.
 *
 * <p>계층: 업무 패키지는 Spring 이벤트만 발행하고 이 클래스를 모른다. 이 클래스(web 쪽)가 업무 이벤트를 구독하고,
 * 주인 조회는 서비스({@link CameraService})를 통한다 — 방향은 web → 업무 한 방향.
 *
 * <p>리스너 본문은 전송 풀에 일을 넣고 바로 돌아온다 — 커밋 스레드·gRPC 수신 스레드가 DB 조회나 소켓 쓰기를 기다리지 않는다.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class StreamBroadcaster {

    static final String UNKNOWN_CREATED = "unknown.created";
    static final String UNKNOWN_UPDATED = "unknown.updated";
    static final String PROFILE_CHANGED = "profile.changed";
    static final String EVENT_CREATED = "event.created";
    static final String EVENT_UPDATED = "event.updated";
    static final String EVENT_DELETED = "event.deleted";

    private final StreamRegistry registry;
    private final CameraService cameras;
    /** event.created 의 접기 관계(같은 도착 — {@link com.spatialcam.server.event.EventFolds}). */
    private final EventFeedStore feed;
    /** 조각 도착 → 그 체류의 이벤트 id. */
    private final com.spatialcam.server.recording.RecordingStore recordings;

    /*
     * 조각·대표 프레임·체류 이벤트 세 신호는 묶음 집합은 따로지만 타이머 스레드 하나(segmentTimer)를 같이 쓴다 — flush 는 조회 1–2번이라
     * 짧고, DB 가 느리면 셋이 함께 늦어질 뿐 신호를 잃지는 않는다(검토 S3, 문서화).
     */
    /** 조각 신호를 (카메라, episode) 마다 이만큼 모았다가 한 번 보낸다(밀린 조각 수백 개가 한꺼번에 와도 event.updated 는 체류당 한 번). */
    static final long SEGMENT_COALESCE_MS = 3000;
    private final java.util.Set<String> pendingSegments = java.util.concurrent.ConcurrentHashMap.newKeySet();
    /** 대표 프레임 신호의 묶음 — 조각 묶음과 키 공간을 나눈다(키 모양에 기대지 않게, 검토 S2). */
    private final java.util.Set<String> pendingFrames = java.util.concurrent.ConcurrentHashMap.newKeySet();
    /** 체류 이벤트 도착의 묶음 — (카메라, episode) → 그 묶음에 도착한 이벤트 id(이미 event.created 를 받았으니 제외). */
    private final java.util.Map<String, java.util.Set<String>> pendingStays = new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.concurrent.ScheduledExecutorService segmentTimer =
            java.util.concurrent.Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "sse-segment-coalesce");
                t.setDaemon(true);
                return t;
            });

    @jakarta.annotation.PreDestroy
    void stopSegmentTimer() {
        segmentTimer.shutdownNow();
    }

    /**
     * 연속 녹화 조각 저장(검토 S3) → 그 조각에 적힌 체류의 이벤트마다 event.updated(피드가 recording 을 다시 받는다). 수신 경로(gRPC
     * ack 전)에서는 예약만 하고, 체류 이벤트 조회·전송은 모았다가 타이머 스레드에서. 클립 신호(ClipStored)를 다시 쓰지 않는다 —
     * 검색 인덱서를 깨우지 않게.
     */
    @EventListener
    public void on(com.spatialcam.server.clip.SegmentStored e) {
        for (String episode : e.episodeIds()) {
            String key = e.cameraId() + "\n" + episode;
            if (pendingSegments.add(key)) {
                try {
                    segmentTimer.schedule(() -> flushSegment(key, e.cameraId(), episode), SEGMENT_COALESCE_MS,
                            java.util.concurrent.TimeUnit.MILLISECONDS);
                } catch (java.util.concurrent.RejectedExecutionException ex) {
                    pendingSegments.remove(key);   // 종료 중
                }
            }
        }
    }

    private void flushSegment(String key, String cameraId, String episode) {
        pendingSegments.remove(key);   // 먼저 지운다: 조회 중에 온 조각은 다음 묶음으로
        try {
            List<Named> signals = recordings.eventsOf(cameraId, List.of(episode)).stream()
                    .map(id -> new Named(EVENT_UPDATED, new EventUpdatedSignal(id, cameraId))).toList();
            if (!signals.isEmpty()) {
                toOwnerOf(cameraId, signals.toArray(Named[]::new));
            }
        } catch (RuntimeException ex) {
            log.warn("sse segment signal for camera={} dropped: {}", cameraId, ex.getClass().getSimpleName());
        }
    }

    /**
     * 대표 프레임 있는 클립 저장 → 그 이벤트가 체류면 같은 (카메라, episode) 의 다른 이벤트에 event.updated(포스터가 생겼다 — 늦게 온
     * STARTED 클립). 커밋 뒤에만(롤백된 클립은 신호 없음; 트랜잭션 밖 auto-commit 저장은 바로). 조각 신호처럼 수신 경로에서는 예약만
     * 하고, 같은 (카메라, 이벤트) 의 재전송은 {@link #SEGMENT_COALESCE_MS} 동안 한 번으로 모은다. 체류 판정·조회는 타이머 스레드에서.
     */
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void on(com.spatialcam.server.clip.StayFrameStored e) {
        String key = e.cameraId() + "\n" + e.eventId();
        if (pendingFrames.add(key)) {
            try {
                segmentTimer.schedule(() -> flushFrame(key, e.cameraId(), e.eventId()), SEGMENT_COALESCE_MS,
                        java.util.concurrent.TimeUnit.MILLISECONDS);
            } catch (java.util.concurrent.RejectedExecutionException ex) {
                pendingFrames.remove(key);   // 종료 중
            }
        }
    }

    private void flushFrame(String key, String cameraId, String eventId) {
        pendingFrames.remove(key);
        try {
            // 체류(type 1, episode 있음)가 아니면 없음. 이벤트 행의 카메라가 신호의 카메라와 같을 때만 — 대상은 그 카메라의 이벤트뿐
            var stay = recordings.episodesOf(List.of(eventId)).get(eventId);
            if (stay == null || !stay.cameraId().equals(cameraId)) {
                return;
            }
            List<Named> signals = recordings.eventsOf(cameraId, List.of(stay.episodeId())).stream()
                    .filter(id -> !id.equals(eventId))   // 자기 자신은 ClipStored 가 이미 알렸다
                    .map(id -> new Named(EVENT_UPDATED, new EventUpdatedSignal(id, cameraId))).toList();
            if (!signals.isEmpty()) {
                toOwnerOf(cameraId, signals.toArray(Named[]::new));
            }
        } catch (RuntimeException ex) {
            log.warn("sse stay frame signal for camera={} dropped: {}", cameraId, ex.getClass().getSimpleName());
        }
    }

    /**
     * 체류 이벤트 행 도착 → 같은 (카메라, episode) 의 다른 이벤트에 event.updated(검토 S1): 늦게 온 STARTED 행 → ENDED 카드의 포스터,
     * ENDED 행 → STARTED 카드의 끝난 recording. 커밋 뒤에만, 수신 경로에서는 예약만 하고 {@link #SEGMENT_COALESCE_MS} 동안 한 번으로
     * 모은다(밀린 backlog 가 한 체류의 이벤트를 몰아 보내도 체류당 한 번).
     * <p>묶음에 <b>하나만</b> 도착했으면 그 이벤트는 뺀다(event.created 로 받은 응답이 최신). 둘 이상이면 아무도 빼지 않는다 — 먼저 온
     * 쪽은 created 때 받은 응답이 뒤에 온 형제를 모르는 낡은 값이다(검토 S1 [중요]: 같은 창의 STARTED 가 live 로 남음). 리스너 순서가
     * 커밋 순서와 다를 수 있어 "마지막 도착만 뺀다" 도 안전하지 않다. 대가는 체류당 최대 한두 장 중복 재조회.
     */
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void on(com.spatialcam.server.event.StayEventRecorded e) {
        String key = e.cameraId() + "\n" + e.episodeId();
        boolean[] fresh = {false};
        pendingStays.compute(key, (k, arrived) -> {
            if (arrived == null) {
                fresh[0] = true;
                arrived = java.util.concurrent.ConcurrentHashMap.newKeySet();
            }
            arrived.add(e.eventId());
            return arrived;
        });
        if (fresh[0]) {
            try {
                segmentTimer.schedule(() -> flushStay(key, e.cameraId(), e.episodeId()), SEGMENT_COALESCE_MS,
                        java.util.concurrent.TimeUnit.MILLISECONDS);
            } catch (java.util.concurrent.RejectedExecutionException ex) {
                pendingStays.remove(key);   // 종료 중
            }
        }
    }

    private void flushStay(String key, String cameraId, String episode) {
        java.util.Set<String> arrived = pendingStays.remove(key);   // 먼저 뗀다: 조회 중에 온 이벤트는 다음 묶음으로
        if (arrived == null) {
            return;
        }
        java.util.Set<String> skip = arrived.size() == 1 ? arrived : java.util.Set.of();
        try {
            List<Named> signals = recordings.eventsOf(cameraId, List.of(episode)).stream()
                    .filter(id -> !skip.contains(id))
                    .map(id -> new Named(EVENT_UPDATED, new EventUpdatedSignal(id, cameraId))).toList();
            if (!signals.isEmpty()) {
                toOwnerOf(cameraId, signals.toArray(Named[]::new));
            }
        } catch (RuntimeException ex) {
            log.warn("sse stay signal for camera={} dropped: {}", cameraId, ex.getClass().getSimpleName());
        }
    }

    /** 클라이언트에게 보내는 내용 — 식별자만 (내용은 REST 로 다시 받는다). */
    public record UnknownSignal(String eventId, String cameraId) {
    }

    /** @param kind registered | renamed | attached | deleted */
    public record ProfileSignal(String profileId, String cameraId, long version, String kind) {
    }

    /**
     * @param type       피드와 같은 종류 이름 ("FALL", "LOITERING" 등 — EventFeedService.typeName) — 화면이 알림 문구를 고를 때 쓴다
     * @param folds      이 카드로 접혀 목록에서 빠지는 id 들 — 이 체류 시작(LOITERING STARTED)으로 접힌 이동 멈춤(TRANSIT SETTLED),
     *                   그리고 이 체류 끝(ENDED)으로 접힌 같은 체류의 STARTED(체류 카드 합치기 12-07). 화면은 그 카드를 지운다. 없으면 []
     * @param foldedInto 이 이벤트가 이미 도착한 카드로 접혔으면 그 id — 이동 멈춤이면 체류 시작, ENDED 보다 늦게 온 STARTED 면 그
     *                   ENDED. 화면은 이 카드를 그리지 않는다. 없으면 null
     *                   (둘 다 필드 추가만 12-04 — 모르는 화면은 무시해도 재연결·재조회로 서버 목록에 수렴)
     */
    public record EventSignal(String eventId, String cameraId, String type, java.util.List<String> folds,
                              String foldedInto) {
    }

    public record EventUpdatedSignal(String eventId, String cameraId) {
    }

    /** 지워진 이벤트들 — 화면은 이 id 의 카드를 모두 뺀다(체류의 시작·종료, 접혀 있던 도착이 함께 온다). */
    public record EventDeletedSignal(String cameraId, java.util.List<String> eventIds) {
    }

    /**
     * 비밀번호 변경·재설정 → 그 사용자의 열린 연결을 모두 닫는다. 토큰은 연결을 열 때만 검사하므로, 안 닫으면 무효가 된
     * 토큰으로 연 연결이 최대 연결 수명(30분) 동안 신호를 계속 받는다(reviewer I-2, 12-03). 신호가 아니라 연결 정리라 전송 풀을
     * 거치지 않고 그 요청 안에서 바로 닫는다(완료는 소켓 쓰기를 기다리지 않는다). 브라우저는 retry 뒤 다시 붙는다 — 새 쿠키면 통과,
     * 옛 쿠키면 401.
     */
    @EventListener
    public void on(CredentialsChanged e) {
        int closed = registry.closeAll(e.userId());
        if (closed > 0) {
            log.info("credentials changed: closed {} stream(s) of user {}", closed, e.userId());
        }
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void on(UnknownEvents.Recorded e) {
        toOwnerOf(e.cameraId(), UNKNOWN_CREATED, new UnknownSignal(e.eventId(), e.cameraId()));
    }

    /**
     * 스냅샷 저장 → 후보 화면(unknown.updated)과 피드(event.updated) 둘 다. UNKNOWN_DETECTED 피드 항목의 snapshotUrl 이 이때
     * 생기므로 피드가 event.* 만 듣고도 사진을 새로고침 없이 받게 한다(클립 도착과 같은 신호). 주인 조회 1번으로 순서대로 보낸다.
     */
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void on(UnknownEvents.SnapshotStored e) {
        toOwnerOf(e.cameraId(), new Named(UNKNOWN_UPDATED, new UnknownSignal(e.eventId(), e.cameraId())),
                new Named(EVENT_UPDATED, new EventUpdatedSignal(e.eventId(), e.cameraId())));
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void on(ProfileChanged e) {
        toOwnerOf(e.cameraId(), PROFILE_CHANGED,
                new ProfileSignal(e.profileId(), e.cameraId(), e.version(), e.kind().name().toLowerCase()));
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void on(EventRecorded e) {
        registry.execute(() -> {
            try {
                cameras.ownerOf(e.cameraId()).ifPresent(owner -> {
                    EventFeedStore.Folds f = folds(e);
                    List<StreamRegistry.Signal> signals = new java.util.ArrayList<>();
                    signals.add(new StreamRegistry.Signal(EVENT_CREATED, new EventSignal(
                            e.eventId(), e.cameraId(), EventFeedService.typeName(e.type()), f.folds(), f.foldedInto())));
                    // 늦게 온 SETTLED 가 이미 끝난 체류의 STARTED 로 접혔다 → 그 ENDED 카드의 arrivedVia 가 바뀌었다(검토 N6)
                    if (e.type() == 3 && f.foldedInto() != null) {
                        stayEnd(e.cameraId(), f.foldedInto()).ifPresent(end -> signals.add(
                                new StreamRegistry.Signal(EVENT_UPDATED, new EventUpdatedSignal(end, e.cameraId()))));
                    }
                    registry.sendTo(owner, signals);
                });
            } catch (RuntimeException ex) {
                log.warn("sse signal {} for camera={} dropped: {}", EVENT_CREATED, e.cameraId(), ex.toString());
            }
        });
    }

    /** 접기 관계는 배회·이동만 본다. 조회 실패는 접기 없이 신호를 보낸다(화면은 재조회 때 서버 목록으로 맞춰진다). */
    private EventFeedStore.Folds folds(EventRecorded e) {
        if (e.type() != 1 && e.type() != 3) {
            return EventFeedStore.Folds.NONE;
        }
        try {
            return feed.foldsOf(e.cameraId(), e.eventId());
        } catch (RuntimeException ex) {
            log.warn("sse fold lookup for camera={} failed: {}", e.cameraId(), ex.getClass().getSimpleName());
            return EventFeedStore.Folds.NONE;
        }
    }

    /** 클립 도착 → 피드 항목에 재생 링크가 생긴다. */
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void on(ClipStored e) {
        toOwnerOf(e.cameraId(), EVENT_UPDATED, new EventUpdatedSignal(e.eventId(), e.cameraId()));
    }

    /**
     * 설명 수정(6-3 D)·프로필 삭제의 이름 정리 → 피드 항목의 description 이 바뀌었다. 클립 도착과 같은 신호라 대시보드는 그 항목만 다시 받는다
     * (다른 기기에도 반영). 수정 요청은 트랜잭션 안이라 롤백되면 신호도 없다. 문장은 싣지 않는다 — 식별자만.
     * 끝난 체류의 STARTED 면 그 ENDED 에도 보낸다 — ENDED 에 자기 수정본이 없으면 STARTED 수정본을 보여 주기 때문이다(검토 N6).
     * ENDED 조회는 전송 풀에서(커밋 리스너 스레드를 붙잡지 않게).
     */
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void on(EventTagEdited e) {
        registry.execute(() -> {
            try {
                List<Named> signals = new java.util.ArrayList<>();
                signals.add(new Named(EVENT_UPDATED, new EventUpdatedSignal(e.eventId(), e.cameraId())));
                stayEnd(e.cameraId(), e.eventId()).ifPresent(end ->
                        signals.add(new Named(EVENT_UPDATED, new EventUpdatedSignal(end, e.cameraId()))));
                cameras.ownerOf(e.cameraId()).ifPresent(owner -> registry.sendTo(owner, signals.stream()
                        .map(s -> new StreamRegistry.Signal(s.name(), s.signal())).toList()));
            } catch (RuntimeException ex) {
                log.warn("sse signal {} for camera={} dropped: {}", EVENT_UPDATED, e.cameraId(), ex.toString());
            }
        });
    }

    /** 이 STARTED 를 접은 ENDED — 조회 실패는 신호를 덜 보낼 뿐(화면은 재조회로 맞춰진다). */
    private java.util.Optional<String> stayEnd(String cameraId, String startedId) {
        try {
            return feed.stayEndOf(cameraId, startedId);
        } catch (RuntimeException ex) {
            log.warn("sse stay end lookup for camera={} failed: {}", cameraId, ex.getClass().getSimpleName());
            return java.util.Optional.empty();
        }
    }

    /**
     * 이벤트 삭제 → 그 카드들을 화면에서 뺀다(다른 기기에도). 삭제 트랜잭션 안에서 발행되므로 롤백되면 신호도 없다.
     * event.updated 를 쓰지 않는 이유: 그 신호는 "그 항목을 다시 받아라" 라서 받는 쪽이 404 를 만난다.
     */
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void on(com.spatialcam.server.event.EventsDeleted e) {
        toOwnerOf(e.cameraId(), EVENT_DELETED, new EventDeletedSignal(e.cameraId(), e.eventIds()));
    }

    private void toOwnerOf(String cameraId, String name, Object signal) {
        toOwnerOf(cameraId, new Named(name, signal));
    }

    /**
     * 신호 여러 개를 같은 주인에게 순서대로(주인 조회 1번) — 연결마다 한 task 에서 차례로 보내므로 이 묶음 안의 순서는 보장된다.
     * 서로 다른 발행 사이의 순서는 보장하지 않는다({@link StreamRegistry} 클래스 설명).
     */
    private void toOwnerOf(String cameraId, Named... signals) {
        registry.execute(() -> {
            try {
                cameras.ownerOf(cameraId).ifPresent(owner -> registry.sendTo(owner, Arrays.stream(signals)
                        .map(s -> new StreamRegistry.Signal(s.name(), s.signal())).toList()));
            } catch (RuntimeException ex) {
                // DB 일시 장애 등 — 신호를 잃을 뿐, 클라이언트는 재연결·재조회로 수렴한다
                log.warn("sse signal {} for camera={} dropped: {}", signals[0].name(), cameraId, ex.toString());
            }
        });
    }

    private record Named(String name, Object signal) {
    }
}
