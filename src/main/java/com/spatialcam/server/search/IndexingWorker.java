package com.spatialcam.server.search;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import com.spatialcam.server.event.EventRecorded;
import com.spatialcam.server.search.EventIndexStore.Task;
import com.spatialcam.server.search.IndexingFailures.Kind;
import com.spatialcam.server.search.KoreanSentenceRenderer.Rendered;
import com.spatialcam.server.search.QdrantClient.CollectionInfo;
import com.spatialcam.server.search.QdrantClient.IndexPoint;

/**
 * RAG 인덱싱 워커 (rag_design 9.3). Postgres(원본) → 문장 렌더링 → 임베딩 → Qdrant(파생) → 장부(event_index).
 *
 * <h2>스레드</h2>
 * <b>단일 스레드</b>("rag-indexer")에서만 일한다 — 장부·Qdrant 쓰기의 동시성 문제를 구조로 없앤다({@link EventIndexStore}
 * 계약). AFTER_COMMIT 알림({@link EventRecorded})은 그 스레드에 "한 번 돌아라" 를 맡기기만 하고(이미 맡겨 둔 게 있으면 합친다),
 * 정확성은 주기 sweep(기본 30 s)이 보장한다 — 알림이 유실돼도 수렴. 수신 경로(gRPC 스레드)는 RAG 를 기다리지 않는다.
 *
 * <h2>준비 (결정 A)</h2>
 * 처음 임베딩 서비스가 ready 를 주면 차원을 확인하고 Qdrant 컬렉션·alias 를 만든다(없을 때). 기존 컬렉션과 차원이 다르면
 * <b>RAG 만 끈다</b>({@link RagStatus.State#DISABLED}, ERROR 1회) — 서버 기동·이벤트 수신은 계속. 준비 전·장애 중에는 전역
 * backoff 로 쉰다.
 *
 * <h2>실패</h2>
 * {@link IndexingFailures} 의 분류대로: 의존 서비스 장애는 워커 전체 backoff(이벤트 attempts 그대로), 이벤트 고유 실패만
 * attempts + 1, 상한(기본 5)에 닿으면 WARN 1회 후 자동 재시도에서 빠진다. Qdrant 에 포인트가 없으면 장부를 리셋하고 바로 upsert.
 *
 * <h2>범위 (6-1)</h2>
 * text 벡터만 쓴다. 이미지(frame / person, 6-2)는 장부 계약만 유지하고 할 일로 가져오지 않는다({@link #WITH_IMAGE}).
 * 이름 변경 재렌더링(6-3)은 장부에 text_profile_version 만 기록한다.
 *
 * <h2>개인정보</h2>
 * 로그에는 event_id·횟수·상태 코드만. 문장·이름·검색어는 남기지 않는다(rag_design 12절).
 */
@Component
@ConditionalOnProperty(prefix = "spatialcam.rag", name = "enabled", havingValue = "true")
public class IndexingWorker implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(IndexingWorker.class);

    /** 6-1: 이미지 벡터는 아직 쓰지 않는다 → image 만 남은 이벤트를 가져오지 않는다. 6-2 에서 true. */
    static final boolean WITH_IMAGE = false;

    static final String THREAD_NAME = "rag-indexer";

    /** 사이클 결과 (테스트·진단용). */
    enum Cycle { DISABLED, PAUSED, NOT_READY, IDLE, WORKED, DEPENDENCY_DOWN }

    private final EventIndexStore ledger;
    private final RenderInputStore inputs;
    private final KoreanSentenceRenderer renderer;
    private final EmbeddingClient embedding;
    private final QdrantClient qdrant;
    private final RagProperties properties;
    private final RagStatus status;
    private final Clock clock;

    private final AtomicBoolean wakePending = new AtomicBoolean();
    private volatile ScheduledExecutorService executor;

    // ---- 아래는 워커 스레드만 읽고 쓴다 (테스트는 cycle() 을 직접 부르고 executor 를 띄우지 않는다)
    private int dependencyFailures;
    private Instant pausedUntil = Instant.MIN;
    private String textModel;
    private int textDim;

    public IndexingWorker(EventIndexStore ledger, RenderInputStore inputs, KoreanSentenceRenderer renderer,
                          EmbeddingClient embedding, QdrantClient qdrant, RagProperties properties, RagStatus status) {
        this(ledger, inputs, renderer, embedding, qdrant, properties, status, Clock.systemUTC());
    }

    IndexingWorker(EventIndexStore ledger, RenderInputStore inputs, KoreanSentenceRenderer renderer,
                   EmbeddingClient embedding, QdrantClient qdrant, RagProperties properties, RagStatus status,
                   Clock clock) {
        this.ledger = ledger;
        this.inputs = inputs;
        this.renderer = renderer;
        this.embedding = embedding;
        this.qdrant = qdrant;
        this.properties = properties;
        this.status = status;
        this.clock = clock;
    }

    // ---------------------------------------------------------------- 깨우기·수명

    /** 새 이벤트가 커밋됐다 → 워커를 깨운다(인덱싱 대상 종류만). 직접 처리하지 않는다. */
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void on(EventRecorded e) {
        if (e.type() == KoreanSentenceRenderer.TYPE_LOITERING || e.type() == KoreanSentenceRenderer.TYPE_FALL
                || e.type() == KoreanSentenceRenderer.TYPE_TRANSIT) {
            wake();
        }
    }

    /** 워커 스레드에 한 사이클을 맡긴다. 이미 맡겨 둔 사이클이 있으면 합친다(알림 폭주가 큐를 쌓지 않게). */
    public void wake() {
        ScheduledExecutorService ex = executor;
        if (ex == null || !wakePending.compareAndSet(false, true)) {
            return;
        }
        try {
            ex.execute(() -> {
                wakePending.set(false);
                runCycle();
            });
        } catch (RejectedExecutionException stopping) {
            wakePending.set(false);
        }
    }

    @Override
    public void start() {
        ScheduledExecutorService ex = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, THREAD_NAME);
            t.setDaemon(true);
            return t;
        });
        RagProperties.Indexing cfg = properties.indexing();
        ex.scheduleWithFixedDelay(this::runCycle, cfg.startDelay().toMillis(), cfg.sweepInterval().toMillis(),
                TimeUnit.MILLISECONDS);
        executor = ex;
    }

    @Override
    public void stop() {
        ScheduledExecutorService ex = executor;
        executor = null;
        if (ex != null) {
            ex.shutdownNow();
            try {
                ex.awaitTermination(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    @Override
    public boolean isRunning() {
        return executor != null;
    }

    /** 예외가 새어 나가면 scheduleWithFixedDelay 가 이후 실행을 멈춘다 → 여기서 막는다. */
    private void runCycle() {
        try {
            cycle();
        } catch (RuntimeException e) {
            // 메시지는 남기지 않는다 — DB 예외 등에 어떤 값이 섞일지 보장할 수 없다
            log.error("RAG indexing cycle failed unexpectedly: {}", e.getClass().getName());
        }
    }

    // ---------------------------------------------------------------- 한 사이클

    /** 한 사이클(동기). 워커 스레드에서만 — 테스트는 executor 없이 직접 부른다. */
    Cycle cycle() {
        if (status.state() == RagStatus.State.DISABLED) {
            return Cycle.DISABLED;
        }
        Instant now = clock.instant();
        if (now.isBefore(pausedUntil)) {
            return Cycle.PAUSED;
        }
        if (status.state() != RagStatus.State.READY) {
            try {
                if (!initialize()) {
                    pause("embedding service not ready");
                    return Cycle.NOT_READY;
                }
            } catch (RagDependencyException e) {
                pause(e.getMessage());
                return Cycle.NOT_READY;
            }
            if (status.state() == RagStatus.State.DISABLED) {
                return Cycle.DISABLED;
            }
        }

        List<Task> tasks = ledger.due(now, properties.indexing().batchSize(), properties.maxAttempts(), WITH_IMAGE);
        if (tasks.isEmpty()) {
            resumed();
            return Cycle.IDLE;
        }
        try {
            process(tasks);
        } catch (DependencyDown e) {
            if (e.reinitialize) {
                status.restart();
            }
            pause(e.getMessage());
            return status.state() == RagStatus.State.DISABLED ? Cycle.DISABLED : Cycle.DEPENDENCY_DOWN;
        }
        resumed();
        return Cycle.WORKED;
    }

    /**
     * 임베딩 서비스 health → 차원 확인 → 컬렉션·alias 준비. false = 아직 준비 안 됨(다음에 다시).
     * 차원 불일치면 RAG 를 끄고 true(더 시도하지 않는다).
     */
    private boolean initialize() {
        EmbeddingClient.Health h = embedding.health();
        if (!h.ready() || h.textDim() == null || h.clipDim() == null) {
            return false;
        }
        Map<String, Integer> wanted = Map.of(QdrantClient.TEXT, h.textDim(),
                QdrantClient.FRAME, h.clipDim(), QdrantClient.PERSON, h.clipDim());
        Optional<String> target = qdrant.aliasTarget();
        String collection = target.orElse(qdrant.alias() + "_v1");
        Optional<CollectionInfo> existing = qdrant.collection(collection);
        if (existing.isPresent() && !existing.get().vectorSizes().equals(wanted)) {
            disable("embedding dims " + wanted + " differ from Qdrant collection " + collection + " "
                    + existing.get().vectorSizes() + " — rebuild the index (rag_design 9.5)");
            return true;
        }
        if (existing.isEmpty()) {
            qdrant.createCollection(collection, wanted);
        }
        if (target.isEmpty()) {
            qdrant.pointAliasTo(collection);
        }
        textModel = h.textModel();
        textDim = h.textDim();
        status.ready();
        log.info("RAG index ready: alias={} collection={} text={} ({}d) clip={} ({}d)", qdrant.alias(), collection,
                h.textModel(), h.textDim(), h.clipModel(), h.clipDim());
        return true;
    }

    /** 렌더링 → (배치) 임베딩 → 이벤트별 Qdrant 쓰기 → 장부. 의존 서비스 장애면 {@link DependencyDown}. */
    private void process(List<Task> tasks) {
        List<Prepared> toEmbed = new ArrayList<>();
        for (Task task : tasks) {
            if (!task.needsText()) {
                continue;   // WITH_IMAGE = false 라 오지 않는다 (6-2 에서 이미지 처리)
            }
            Optional<RenderInput> input = inputs.load(task.eventId());
            if (input.isEmpty()) {
                continue;   // 그 사이 사라진 이벤트
            }
            Rendered rendered;
            try {
                rendered = renderer.render(input.get());
            } catch (IllegalArgumentException e) {
                eventFailed(task, "render failed: " + e.getClass().getSimpleName());
                continue;
            }
            long version = input.get().profileVersion();
            if (task.pointExists() && rendered.hash().equals(task.textHash())) {
                // 같은 문장이 이미 그 포인트에 있다(태그 수정 후 되돌림, 이름 변경이 문장을 안 바꿈 등) → 재임베딩 생략
                ledger.markTextIndexed(task.eventId(), rendered.hash(), version, textModel, task.textGeneration(),
                        clock.instant());
                continue;
            }
            toEmbed.add(new Prepared(task, rendered, version));
        }
        if (toEmbed.isEmpty()) {
            return;
        }
        Map<Prepared, float[]> vectors = embed(toEmbed);
        write(vectors);
    }

    /** 배치 임베딩. 배치가 이벤트 탓으로 실패하면 이벤트별로 다시 보내 범인만 실패 처리한다. */
    private Map<Prepared, float[]> embed(List<Prepared> batch) {
        Map<Prepared, float[]> out = new LinkedHashMap<>();
        try {
            List<float[]> vs = embedding.embedPassages(batch.stream().map(p -> p.rendered.sentence()).toList()).vectors();
            for (int i = 0; i < batch.size(); i++) {
                out.put(batch.get(i), checkDim(vs.get(i)));
            }
            return out;
        } catch (RagDependencyException e) {
            Kind kind = IndexingFailures.classify(e);
            if (kind == Kind.DEPENDENCY || kind == Kind.REINITIALIZE) {
                throw new DependencyDown(e.getMessage(), false);
            }
            if (batch.size() == 1) {
                // 한 건뿐: 4xx·해석 불가는 그 이벤트 탓, 500 은 비교할 다른 이벤트가 없으니 장애로 본다
                if (kind == Kind.EVENT) {
                    eventFailed(batch.get(0).task, e.getMessage());
                    return out;
                }
                throw new DependencyDown(e.getMessage(), false);
            }
        }
        // 배치가 SUSPECT(500) / EVENT(4xx·해석 불가) — 한 건씩 보내 누구 탓인지 가린다
        Suspects suspects = new Suspects();
        for (Prepared p : batch) {
            try {
                out.put(p, checkDim(embedding.embedPassages(List.of(p.rendered.sentence())).vectors().get(0)));
                suspects.succeeded();
            } catch (RagDependencyException e) {
                switch (IndexingFailures.classify(e)) {
                    case DEPENDENCY, REINITIALIZE -> throw new DependencyDown(e.getMessage(), false);
                    case SUSPECT -> suspects.add(p.task, e.getMessage());
                    case EVENT -> eventFailed(p.task, e.getMessage());
                }
            }
        }
        suspects.settle();
        return out;
    }

    /** 이벤트별 Qdrant 쓰기 → 성공하면 장부. */
    private void write(Map<Prepared, float[]> vectors) {
        Suspects suspects = new Suspects();
        for (Map.Entry<Prepared, float[]> entry : vectors.entrySet()) {
            Prepared p = entry.getKey();
            Map<String, float[]> named = Map.of(QdrantClient.TEXT, entry.getValue());
            try {
                if (p.task.pointExists()) {
                    try {
                        qdrant.updateVectors(p.task.eventId(), named);
                    } catch (RagDependencyException.PointNotFound gone) {
                        // 장부는 "있음" 인데 Qdrant 에 없다(볼륨 유실·재구축) → 장부를 비우고 새로 만든다. 실패로 세지 않는다
                        ledger.resetPoint(p.task.eventId());
                        qdrant.upsert(point(p.task), named);
                    }
                } else {
                    qdrant.upsert(point(p.task), named);
                }
                suspects.succeeded();
                boolean recorded = ledger.markTextIndexed(p.task.eventId(), p.rendered.hash(), p.profileVersion,
                        textModel, p.task.textGeneration(), clock.instant());
                if (!recorded) {
                    log.debug("RAG index: event {} changed while indexing, will be redone", p.task.eventId());
                }
            } catch (RagDependencyException e) {
                switch (IndexingFailures.classify(e)) {
                    case DEPENDENCY -> throw new DependencyDown(e.getMessage(), false);
                    case REINITIALIZE -> throw new DependencyDown(e.getMessage(), true);
                    case SUSPECT -> suspects.add(p.task, e.getMessage());
                    case EVENT -> eventFailed(p.task, e.getMessage());
                }
            }
        }
        suspects.settle();
    }

    private static IndexPoint point(Task t) {
        return IndexPoint.of(t.eventId(), t.cameraId(), t.wallTime(), t.type(), t.classId(), t.episodeKey());
    }

    /** 응답 벡터가 확인해 둔 차원과 다르면 임베딩 모델이 바뀐 것 — 이벤트 탓이 아니고 재구축 없이는 안 고쳐진다. */
    private float[] checkDim(float[] v) {
        if (v.length != textDim) {
            disable("embedding text dim changed to " + v.length + " (collection expects " + textDim
                    + ") — rebuild the index (rag_design 9.5)");
            throw new DependencyDown("embedding dim changed", false);
        }
        return v;
    }

    // ---------------------------------------------------------------- 실패 기록

    /** 그 이벤트 고유의 실패: attempts + 1, 이벤트별 backoff. 상한에 닿으면 WARN 1회(이후 due 에서 빠진다). */
    private void eventFailed(Task task, String error) {
        int attempts = task.attempts() + 1;
        ledger.recordFailure(task.eventId(), error, clock.instant().plus(backoff(attempts)));
        if (attempts >= properties.maxAttempts()) {
            log.warn("RAG indexing gave up on event {} after {} attempts: {}", task.eventId(), attempts, error);
        }
    }

    /** 의존 서비스 장애: 워커 전체가 쉰다(지수 backoff, 상한 retryMax). 연속 장애의 첫 번째만 WARN. */
    private void pause(String reason) {
        dependencyFailures++;
        Duration wait = backoff(dependencyFailures);
        pausedUntil = clock.instant().plus(wait);
        if (dependencyFailures == 1) {
            log.warn("RAG indexing paused: {} (retrying with backoff, events are not counted as failed)", reason);
        } else {
            log.debug("RAG indexing still paused ({}): {}, next try in {}", dependencyFailures, reason, wait);
        }
    }

    private void resumed() {
        if (dependencyFailures > 0) {
            log.info("RAG indexing resumed after {} paused cycles", dependencyFailures);
        }
        dependencyFailures = 0;
        pausedUntil = Instant.MIN;
    }

    private void disable(String reason) {
        status.disable(reason);
        log.error("RAG disabled (server keeps running, events are still received): {}", reason);
    }

    /** n 번째 실패의 대기: retryBase × 2^(n−1), 상한 retryMax. */
    Duration backoff(int n) {
        RagProperties.Indexing cfg = properties.indexing();
        int shift = Math.min(Math.max(n - 1, 0), 30);
        Duration d = cfg.retryBase().multipliedBy(1L << shift);
        return d.compareTo(cfg.retryMax()) > 0 ? cfg.retryMax() : d;
    }

    /** 테스트·진단용. */
    Instant pausedUntil() {
        return pausedUntil;
    }

    // ---------------------------------------------------------------- 보조 타입

    private record Prepared(Task task, Rendered rendered, long profileVersion) {
    }

    /** 의존 서비스 장애로 이 사이클을 멈춘다. 이미 처리한 이벤트의 기록은 남는다. */
    private static final class DependencyDown extends RuntimeException {

        final boolean reinitialize;

        DependencyDown(String message, boolean reinitialize) {
            super(message, null, false, false);
            this.reinitialize = reinitialize;
        }
    }

    /**
     * HTTP 500 판정: 같은 단계에서 이 사이클의 다른 이벤트가 성공했으면 서비스는 살아 있다 → 그 이벤트 탓(attempts + 1).
     * 아무도 성공하지 못했으면 장애로 보고 attempts 를 올리지 않는다.
     */
    private final class Suspects {

        private final Map<Task, String> failed = new LinkedHashMap<>();
        private boolean anySuccess;

        void add(Task task, String error) {
            failed.put(task, error);
        }

        void succeeded() {
            anySuccess = true;
        }

        void settle() {
            if (failed.isEmpty()) {
                return;
            }
            if (!anySuccess) {
                throw new DependencyDown(failed.values().iterator().next(), false);
            }
            failed.forEach(IndexingWorker.this::eventFailed);
        }
    }
}
