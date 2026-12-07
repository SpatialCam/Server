package com.spatialcam.server.search;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.SmartLifecycle;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import com.spatialcam.server.clip.ClipStored;
import com.spatialcam.server.profile.ProfileChanged;
import com.spatialcam.server.storage.ObjectStorage;
import com.spatialcam.server.storage.ObjectStorageException;

import com.spatialcam.server.event.EventRecorded;
import com.spatialcam.server.event.EventTagEdited;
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
 * <h2>준비 (결정 A, 2026-11-30 수정)</h2>
 * 임베딩 서비스가 ready(모델 이름·차원 포함)를 주면 차원을 확인하고 Qdrant 컬렉션·alias·payload 인덱스를 준비한다.
 * <ul>
 *   <li>컬렉션을 <b>새로 만들어야</b> 했으면(첫 배포, 볼륨 유실, 삭제) 만들기 전에 장부 전체를 리셋한다 — 장부는 "인덱싱됨" 인데
 *       컬렉션이 비어 검색이 조용히 빈 결과를 내지 않게.</li>
 *   <li>payload 인덱스는 매 초기화에서 멱등으로 다시 건다 — 컬렉션 생성 후 인덱스 생성이 실패했어도 채워진다.</li>
 *   <li><b>차원 불일치</b>(기존 컬렉션 ≠ 임베딩, 실행 중 응답 차원 변경)는 의존 장애처럼 워커 전체 backoff 로 재시도하고 매번
 *       ERROR. 그 사이 맞는 모델로 되돌리면 자동 복구. <b>연속</b> max-dimension-mismatches(기본 5)번이면 RAG 를 끈다
 *       인덱싱만 멈춘다({@link RagStatus.State#INDEXING_STOPPED}) — 검색은 막지 않는다(요청마다 시도). 이벤트는 실패로
 *       기록하지 않는다 — 장부에 미처리로 남아 설정을 고친 뒤 인덱싱된다.</li>
 *   <li>서버 기동·이벤트 수신(REQ-01)은 어떤 경우에도 영향 없음.</li>
 * </ul>
 *
 * <h2>실패</h2>
 * {@link IndexingFailures} 의 분류 + 같은 사이클의 다른 이벤트와 비교:
 * <ul>
 *   <li>의존 장애(IO·503 등): 워커 전체 backoff(5 s × 2^(n−1), 상한 10 min), 이벤트 attempts 그대로, 무한 재시도.</li>
 *   <li>4xx·해석 불가·500: 같은 단계에서 다른 이벤트가 성공했으면 그 이벤트 탓(attempts + 1). 아무도 성공하지 못했고
 *       2건 이상 실패했으면 서비스 전체 문제로 보고 장애 처리(세지 않음) — 스키마 불일치 422·프록시 HTML 같은 설정 문제로
 *       대기 이벤트가 몇 분 만에 전부 포기되지 않게. 혼자 있는 한 건은 4xx·해석 불가면 그 이벤트 탓, 500 이면 장애.</li>
 *   <li>그 이벤트 고유 실패가 max-attempts(기본 5)에 닿으면 WARN 1회 후 자동 재시도에서 빠진다.</li>
 *   <li>Postgres 오류: 장애처럼 쉰다(이벤트 탓이 아니다).</li>
 *   <li>한계(사용자 결정): 특정 이벤트만 500 을 내는데 대기 이벤트가 그것뿐이면 비교할 대상이 없어 장애로 보고 쉰다. 새 이벤트가
 *       들어오면 같은 배치에서 판정된다 — 그 동안 새 이벤트의 인덱싱 지연은 최대 retry-max(10 min).</li>
 * </ul>
 *
 * <h2>범위 (6-2)</h2>
 * text 벡터 + 이미지 벡터(대표 프레임 전체 = frame, 같은 프레임 이벤트의 주체 crop = person — {@link ImageCrop}).
 * 이벤트당 Qdrant 쓰기 1회, text·image 의 실패 상태는 장부에서 따로(V13), 이미지 쪽 의존 장애는 이미지 단계만 쉰다
 * ({@link #imagePause} — 텍스트는 계속). 대표 프레임이 바뀌면(클립 재전송) 다시 한다(V13 image_source_at). 이미지는 설정
 * {@code spatialcam.rag.indexing.images} 로 끌 수 있다(끄면 6-1 동작).
 *
 * <h2>이름 변경 재렌더링 (6-3 C)</h2>
 * 프로필이 바뀌면(카메라 version +1, {@link ProfileChanged} 로 깨움) 그 카메라의 이벤트가 due 에 다시 나온다. 다시 렌더링해 문장
 * hash·모델이 같으면(그 사람이 나오지 않는 이벤트) Qdrant 를 부르지 않고 version 만 기록하고, 다르면 재임베딩해 같은 포인트에
 * 쓴다. version 은 렌더링 <b>전에</b> 읽으므로 렌더링 중에 또 바뀌면 옛 version 이 기록돼 다음 사이클이 다시 한다.
 *
 * <h2>개인정보</h2>
 * 로그에는 event_id·횟수·상태 코드만. 문장·이름·검색어는 남기지 않는다(rag_design 12절).
 */
@Component
@ConditionalOnProperty(prefix = "spatialcam.rag", name = "enabled", havingValue = "true")
public class IndexingWorker implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(IndexingWorker.class);

    static final String THREAD_NAME = "rag-indexer";
    /** 같은 이벤트에서 이미지 임베딩이 이만큼 연속으로 멈추면(서비스 health 정상일 때) 그 이벤트 탓으로 센다. */
    static final int STALLS_BEFORE_BLAME = 3;
    static final int MAX_STALL_ENTRIES = 256;
    /** 대표 프레임이 바뀌어 지울 수 있는 이미지 벡터들. */
    private static final List<String> IMAGE_VECTORS = List.of(QdrantClient.FRAME, QdrantClient.PERSON);
    /** 대표 프레임 크기 상한 — 임베딩 서비스 기본 EMBED_MAX_IMAGE_BYTES(5 MiB, 넘으면 413)와 같다. 엣지 대표 프레임은 수십 KB. */
    static final int MAX_KEYFRAME_BYTES = 5 * 1024 * 1024;

    /** 사이클 결과 (테스트·진단용). */
    enum Cycle { STOPPED, PAUSED, NOT_READY, IDLE, WORKED, DEPENDENCY_DOWN }

    private enum Init { READY, NOT_READY, MISMATCH }

    private final EventIndexStore ledger;
    private final RenderInputStore inputs;
    private final KoreanSentenceRenderer renderer;
    private final EmbeddingClient embedding;
    private final QdrantClient qdrant;
    /** 대표 프레임 읽기(이미지 벡터). */
    private final ObjectStorage storage;
    private final RagProperties properties;
    private final RagStatus status;
    private final Clock clock;

    private final AtomicBoolean wakePending = new AtomicBoolean();
    private volatile ScheduledExecutorService executor;
    /**
     * 이어 붙인 다음 사이클이 이 시각(nanoTime) 전에는 돌지 않는다 — 이어 붙일 때만 now + chain-delay 로 기록한다(runCycle).
     * 쓰는 곳은 워커 스레드(이어 붙일 때)와 {@link #start()}(executor 를 만들기 전 — 워커 스레드가 아직 없어 경합 없음) 뿐이고,
     * wake 를 부르는 스레드(gRPC AFTER_COMMIT 등)가 읽는다. 평시(백로그 없음)에는 이미 지난 시각이라 wake 는 바로 돈다.
     */
    private volatile long gapUntilNanos = System.nanoTime();

    // ---- 아래는 워커 스레드만 읽고 쓴다 (테스트는 cycle() 을 직접 부르고 executor 를 띄우지 않는다)
    private int dependencyFailures;
    private int dimensionMismatches;
    /** 마지막 사이클이 due 로 배치를 꽉 채워 가져왔는가 — 이어 붙이기 조건 하나(runCycle). */
    private boolean lastBatchFull;
    /** 마지막 사이클이 장부를 바꾼 건수(인덱싱 기록·실패 기록) — 0 이면 이어 붙여도 같은 일을 또 가져오므로 이어 붙이지 않는다. */
    private int ledgerChanges;
    /** 실행한 사이클 수(sweep·wake·이어 붙이기 모두) — 테스트·진단용. 워커 스레드만 쓴다. */
    private final java.util.concurrent.atomic.AtomicInteger cyclesRun = new java.util.concurrent.atomic.AtomicInteger();
    private Instant pausedUntil = Instant.MIN;
    /** 이미지 단계만 쉬는 시각 — 스토리지·이미지 임베딩 장애가 텍스트 인덱싱을 막지 않게(S1). */
    private Instant imagePausedUntil = Instant.MIN;
    private int imageDependencyFailures;
    /**
     * 이벤트별 이미지 임베딩 정지 횟수 — 특정 이미지가 서비스를 넘어뜨리는지 가린다. <b>그 이벤트 자신이</b> 성공하거나 탓으로 세질
     * 때만 지운다(다른 이벤트의 성공으로 지우면, 새 이벤트가 계속 들어올 때 문제 프레임이 영영 판정되지 않고 이미지 pause 만
     * 길어진다 — 리뷰 S1). 크기는 {@value #MAX_STALL_ENTRIES} 로 묶는다(넘으면 비운다 — 판정이 늦어질 뿐 틀리지 않는다).
     */
    private final Map<String, Integer> stalls = new HashMap<>();
    /** 이번 사이클에 텍스트 포기로 포인트째 지운 이벤트 — 같은 사이클의 이미지 쓰기는 PointNotFound·resetPoint 없이 바로 upsert. */
    private final Set<String> droppedPoints = new HashSet<>();
    /** 옛 text 벡터 삭제가 거부되어 미룬 이벤트(WARN 1회용, 크기 {@value #MAX_STALL_ENTRIES} 로 묶음). */
    private final Set<String> dropWarned = new HashSet<>();
    /** 현재 임베딩 모델 — health 에서, 이후 임베딩 응답마다 갱신. 장부에 기록하고 same-hash 생략 판단에 쓴다. */
    private String textModel;
    private int textDim;
    /** 현재 CLIP 모델·차원 — health 에서(이미지 응답마다 모델 갱신). 장부 image_model 에 기록. */
    private String imageModel;
    private int clipDim;
    /** 지표(인덱싱 결과 수). Spring 밖(단위 테스트)에서는 기록하지 않는다. */
    private com.spatialcam.server.metrics.AppMetrics metrics = com.spatialcam.server.metrics.AppMetrics.NOOP;
    /** 지난 sweep 이 가져온 할 일 수(배치 상한까지) — 지표용. 0 이면 밀린 일이 없다. due 조회가 성공했을 때만 갱신한다(실패하면 직전 값). */
    private volatile int lastDue;

    /**
     * 지표 연결: 결과 카운터, 지난 sweep 의 할 일 수, 인덱서 상태(0 STARTING · 1 READY · 2 INDEXING_STOPPED — {@link #stateValue}).
     * 게이지는 메모리 값만 읽는다(긁을 때 DB 를 조회하지 않음).
     */
    @Autowired(required = false)
    void metrics(com.spatialcam.server.metrics.AppMetrics metrics) {
        if (metrics == null) {
            return;
        }
        this.metrics = metrics;
        metrics.gauge("spatialcam.rag.indexing.due", "Tasks the last indexing sweep picked up (up to the batch size)",
                () -> lastDue);
        metrics.gauge("spatialcam.rag.state", "Indexer state: 0 starting, 1 ready, 2 indexing stopped",
                () -> stateValue(status.state()));
    }

    /** Spring 이 쓰는 생성자 — 생성자가 둘이라 명시해야 한다(없으면 rag.enabled=true 기동이 "No default constructor" 로 실패). */
    /** 한 사이클에 지우는 지운 이벤트의 포인트 수 상한(나머지는 다음 사이클). */
    static final int VECTOR_PURGE_BATCH = 200;
    /** 포인트 삭제가 이만큼 연속 실패하면 그 사이클의 정리를 멈춘다(Qdrant 장애 — 남은 건마다 timeout 을 치르지 않게). */
    static final int VECTOR_PURGE_STOP_AFTER = 3;
    private DeletedVectorStore deletedVectors;

    /** 없으면(단위 테스트) 지운 이벤트의 벡터 정리를 하지 않는다. */
    @Autowired(required = false)
    void deletedVectors(DeletedVectorStore deletedVectors) {
        this.deletedVectors = deletedVectors;
    }

    @Autowired
    public IndexingWorker(EventIndexStore ledger, RenderInputStore inputs, KoreanSentenceRenderer renderer,
                          EmbeddingClient embedding, QdrantClient qdrant, ObjectStorage storage, RagProperties properties,
                          RagStatus status) {
        this(ledger, inputs, renderer, embedding, qdrant, storage, properties, status, Clock.systemUTC());
    }

    IndexingWorker(EventIndexStore ledger, RenderInputStore inputs, KoreanSentenceRenderer renderer,
                   EmbeddingClient embedding, QdrantClient qdrant, ObjectStorage storage, RagProperties properties,
                   RagStatus status, Clock clock) {
        this.ledger = ledger;
        this.inputs = inputs;
        this.renderer = renderer;
        this.embedding = embedding;
        this.qdrant = qdrant;
        this.storage = storage;
        this.properties = properties;
        this.status = status;
        this.clock = clock;
    }

    /** 지표 값(대시보드 쿼리가 이 숫자를 쓴다 — enum 순서가 아니라 여기서 고정). 새 상태는 새 숫자. */
    static int stateValue(RagStatus.State state) {
        return switch (state) {
            case STARTING -> 0;
            case READY -> 1;
            case INDEXING_STOPPED -> 2;
        };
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

    /** 클립(대표 프레임)이 커밋됐다 → 이미지 할 일이 생겼을 수 있다. 메타보다 먼저 와도 됨(이벤트 행이 없으면 due 에 안 나오고 sweep 이 수렴). */
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void on(ClipStored e) {
        if (properties.indexing().images()) {
            wake();
        }
    }

    /**
     * 프로필이 바뀌었다(등록·이름 변경·연결·삭제 — 카메라 version +1) → 그 카메라 이벤트의 문장이 바뀌었을 수 있다(6-3 C). 깨우기만
     * 한다 — 대상은 due 가 version 비교로 고르고, 알림이 유실돼도 sweep 이 수렴한다.
     */
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void on(ProfileChanged e) {
        wake();
    }

    /** 이벤트 설명을 고쳤다(6-3 D) → 그 이벤트가 due 에 다시 나온다(장부는 요청 트랜잭션이 이미 무효화). 깨우기만. */
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void on(EventTagEdited e) {
        wake();
    }

    /** 이벤트 삭제 → 그 포인트를 곧 지운다({@link #purgeDeletedVectors}). */
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void on(com.spatialcam.server.event.EventsDeleted e) {
        wake();
    }

    /**
     * 워커 스레드에 한 사이클을 맡긴다. 이미 맡겨 둔 사이클이 있으면 합친다(알림 폭주가 큐를 쌓지 않게).
     * 이어 붙인 사이클의 간격(gapUntilNanos) 안이면 간격이 끝난 뒤에 돈다 — 그 밖에서는 바로 돈다(평시 알림 지연 그대로).
     */
    public void wake() {
        wakeAfter(0);
    }

    /** {@link #wake()} 와 같되 delayNanos 뒤에 — 이어 붙이기가 쓴다. 맡겨 둔 것이 있으면 합친다(그것이 먼저 돈다). */
    private void wakeAfter(long delayNanos) {
        ScheduledExecutorService ex = executor;
        if (ex == null || !wakePending.compareAndSet(false, true)) {
            return;
        }
        schedule(ex, Math.max(delayNanos, gapUntilNanos - System.nanoTime()));
    }

    /** 맡겨 둔 wake 를 delayNanos 뒤에 돌린다(wakePending 은 이미 true). 종료 중이면 표시를 지운다. */
    private void schedule(ScheduledExecutorService ex, long delayNanos) {
        try {
            if (delayNanos <= 0) {
                ex.execute(this::runWake);
            } else {
                ex.schedule(this::runWake, delayNanos, TimeUnit.NANOSECONDS);
            }
        } catch (RejectedExecutionException stopping) {
            wakePending.set(false);
        }
    }

    /**
     * 맡겨 둔 wake 의 실행(워커 스레드). 간격을 여기서 한 번 더 본다 — 사이클 <b>도중</b> 들어온 wake 는 간격이 기록되기 전에
     * "바로" 로 예약됐고, 끝난 사이클의 이어 붙이기 요청은 그것과 합쳐져 버려지므로, 여기서 보지 않으면 간격 없이 이어 붙는다
     * (88f3a8e reviewer S1). 간격 안이면 남은 시간 뒤로 다시 예약한다(wakePending 은 그대로 — 합치기 유지).
     */
    private void runWake() {
        long wait = gapUntilNanos - System.nanoTime();
        if (wait > 0) {
            ScheduledExecutorService ex = executor;
            if (ex != null) {
                schedule(ex, wait);
                return;
            }
        }
        wakePending.set(false);
        if (wait <= 0) {
            runCycle();
        }
    }

    /**
     * 주기 sweep. 이어 붙인 사이클의 간격 안이면 건너뛴다 — 간격 뒤로 예약된 wake 가 반드시 있다(이어 붙이기는 간격을 기록한 뒤
     * 곧바로 wake 를 맡기고, 합쳐져 버려졌다면 이미 맡겨 둔 wake 가 {@link #runWake()} 에서 간격을 지킨다).
     */
    private void sweep() {
        if (gapUntilNanos - System.nanoTime() > 0) {
            return;
        }
        runCycle();
    }

    @Override
    public void start() {
        wakePending.set(false);
        gapUntilNanos = System.nanoTime();   // nanoTime 의 원점은 임의 — 0 으로 두면 "간격 안" 으로 읽힐 수 있다
        ScheduledExecutorService ex = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, THREAD_NAME);
            t.setDaemon(true);
            return t;
        });
        RagProperties.Indexing cfg = properties.indexing();
        ex.scheduleWithFixedDelay(this::sweep, cfg.startDelay().toMillis(), cfg.sweepInterval().toMillis(),
                TimeUnit.MILLISECONDS);
        executor = ex;
    }

    @Override
    public void stop() {
        ScheduledExecutorService ex = executor;
        executor = null;
        if (ex != null) {
            ex.shutdownNow();   // 큐에 남은 wake 는 버려진다 → 아래에서 표시를 지워 재시작 후 wake 가 무시되지 않게
            try {
                ex.awaitTermination(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        wakePending.set(false);
    }

    @Override
    public boolean isRunning() {
        return executor != null;
    }

    /**
     * 예외가 새어 나가면 scheduleWithFixedDelay 가 이후 실행을 멈춘다 → 여기서 막는다.
     *
     * <p><b>이어 붙이기</b>: 사이클이 정상으로 끝났고(WORKED) 배치를 꽉 채워 가져왔고 장부를 한 건 이상 바꿨으면, 다음 sweep 을
     * 기다리지 않고 chain-delay(기본 150 ms) 뒤 같은 executor 에 다음 사이클을 맡긴다(wake 합치기 경로, 단일 스레드 유지). 이게
     * 없으면 백로그가 sweep 주기에 묶여 배치 32건/30 s ≈ 1 건/s 로만 줄었다(실측: 배치 하나는 ≈ 1 s). 간격을 두는 이유는
     * 임베딩 서비스가 질의·문장 임베딩을 같은 잠금으로 처리해서, 쉬지 않고 이어 붙이면 백필 동안 검색 질의가 줄을 서기 때문.
     * <p><b>간격은 보장한다</b>: 이어 붙일 때 gapUntilNanos = now + chain-delay 를 기록하고, 그 전에는 어떤 경로(이어 붙이기·사이클
     * 도중 들어온 알림 wake·sweep)로도 다음 사이클이 돌지 않는다({@link #wakeAfter}, {@link #runWake()}, {@link #sweep()}).
     * 간격은 이어 붙인 직후에만 생긴다 — 백로그가 없을 때 알림 wake 는 지금처럼 바로 돈다. 백필 중 들어온 새 이벤트는 어차피
     * 다음 이어 붙인 사이클의 due 에 들어가므로 알림이 간격만큼 미뤄져도 인덱싱 시점은 같다.
     * <p>바쁜 루프가 없다는 근거(전제를 함께 적는다):
     * <ul>
     *   <li>장애로 쉬는 중(PAUSED·DEPENDENCY_DOWN·NOT_READY)·STOPPED·다 비움(IDLE)·배치가 덜 참 → 이어 붙이지 않는다.</li>
     *   <li>장부를 바꾼 건수가 0 이면 이어 붙이지 않는다 — 다음 due 가 같은 일을 또 가져올 것이기 때문(예: 세대 불일치로 기록이
     *       모두 거부됨).</li>
     *   <li>실패한 이벤트는 next_attempt_at 이 미래로 밀려 다음 due 에서 빠진다 — <b>retry-base &gt; 0 이 전제</b>
     *       (RagProperties 가 기동 시 검증). 포기한 이벤트도 due 에서 빠진다.</li>
     * </ul>
     */
    private void runCycle() {
        try {
            cyclesRun.incrementAndGet();
            if (cycle() == Cycle.WORKED && lastBatchFull && ledgerChanges > 0) {
                long gap = properties.indexing().chainDelay().toNanos();
                gapUntilNanos = System.nanoTime() + gap;   // wake 를 맡기기 전에 — 합쳐질 wake 도 이 간격을 본다
                wakeAfter(gap);
            }
        } catch (RuntimeException e) {
            // 메시지는 남기지 않는다 — 어떤 값이 섞일지 보장할 수 없다. (종료 중 interrupt 로 1회 날 수 있다)
            log.error("RAG indexing cycle failed unexpectedly: {}", e.getClass().getName());
        }
    }

    /**
     * 지운 이벤트의 Qdrant 포인트를 지운다(V23 deleted_events 의 vectors_purged_at 이 비어 있는 것). 사이클 맨 앞, 할 일을 읽기 전에
     * 한다. 포인트를 쓰는 것은 이 스레드뿐이므로(<b>서버 인스턴스가 하나라는 전제</b> — 여러 인스턴스가 같은 색인에 쓰면 다른
     * 인스턴스의 쓰기와는 순서가 보장되지 않는다) 순서는 둘 중 하나다:
     * <ul>
     *   <li>삭제가 이 사이클의 할 일 읽기보다 먼저 커밋 — 이벤트 행이 없어 이 사이클은 그 포인트를 쓰지 않는다.</li>
     *   <li>이 사이클이 이벤트를 읽은 뒤 삭제가 커밋 — 이 사이클이 포인트를 쓸 수 있지만, 지운 기록이 "아직" 으로 남아 다음
     *       사이클의 이 단계가 지운다(삭제가 워커를 깨운다).</li>
     * </ul>
     * 컬렉션이 없어서 난 404 는 지울 것이 없는 것이므로 끝난 것으로 적는다({@link #nothingToRemove}). 그 밖의 실패는 기록을 그대로 두고 다음 사이클에 다시
     * 한다 — 한 건의 실패가 뒤 기록을 막지 않게 계속 진행하되, 연속 {@value #VECTOR_PURGE_STOP_AFTER}건이면 Qdrant 장애로 보고 이번
     * 사이클은 멈춘다. 인덱싱은 막지 않는다. 포인트 삭제는 멱등이다.
     * 그동안에도 검색 결과에는 나오지 않는다: 검색은 색인에서 찾은 id 를 DB 에 있는 이벤트로 다시 거른다.
     */
    private void purgeDeletedVectors() {
        if (deletedVectors == null) {
            return;
        }
        int purged = 0;
        int failed = 0;
        int failedInARow = 0;
        try {
            List<DeletedVectorStore.Deleted> batch = deletedVectors.pending(VECTOR_PURGE_BATCH);
            for (DeletedVectorStore.Deleted d : batch) {
                boolean removed;
                try {
                    qdrant.delete(d.eventId());
                    removed = true;
                } catch (RagDependencyException e) {
                    removed = nothingToRemove(e);
                }
                if (!removed) {
                    failed++;
                    if (++failedInARow >= VECTOR_PURGE_STOP_AFTER) {
                        break;
                    }
                    continue;
                }
                failedInARow = 0;
                deletedVectors.purged(d);
                purged++;
            }
            if (purged == VECTOR_PURGE_BATCH) {
                wake();   // 남은 것 — 이 사이클 뒤에 이어서
            }
        } catch (DataAccessException e) {
            log.warn("removing vectors of deleted events deferred: {}", e.getClass().getSimpleName());
        }
        if (failed > 0) {
            log.warn("removing vectors of deleted events: {} deferred to the next cycle (qdrant)", failed);
        }
        if (purged > 0) {
            log.info("removed the vectors of {} deleted event(s)", purged);
        }
    }

    /**
     * 404 이고 색인 컬렉션이 정말 없을 때만 "지울 것이 없다" 로 본다. 404 만으로는 단정하지 않는다 — 주소 오설정이나 중간 프록시의
     * 404 를 끝난 것으로 적으면 지운 기록이 전부 "정리됨" 이 되고 포인트는 남는다.
     */
    private boolean nothingToRemove(RagDependencyException e) {
        if (e.status() == null || e.status() != 404) {
            return false;
        }
        try {
            return qdrant.aliasTarget().isEmpty();
        } catch (RagDependencyException again) {
            return false;
        }
    }

    // ---------------------------------------------------------------- 한 사이클

    /** 한 사이클(동기). 워커 스레드에서만 — 테스트는 executor 없이 직접 부른다. */
    Cycle cycle() {
        // 지운 이벤트의 벡터 정리는 인덱싱 상태와 무관하게 먼저 한다 — 인덱싱이 꺼졌거나(INDEXING_STOPPED) 임베딩 서비스 장애로
        // 쉬는 중이어도 지운 것은 지워야 한다(Qdrant 만 있으면 된다)
        purgeDeletedVectors();
        if (status.state() == RagStatus.State.INDEXING_STOPPED) {
            return Cycle.STOPPED;
        }
        Instant now = clock.instant();
        if (now.isBefore(pausedUntil)) {
            return Cycle.PAUSED;
        }
        if (status.state() != RagStatus.State.READY) {
            Init init;
            try {
                init = initialize();
            } catch (RagDependencyException e) {
                pause(e.getMessage(), true);
                return Cycle.NOT_READY;
            } catch (DataAccessException e) {
                pause("postgres " + e.getClass().getSimpleName(), true);
                return Cycle.NOT_READY;
            }
            if (init == Init.NOT_READY) {
                pause("embedding service not ready", true);
                return Cycle.NOT_READY;
            }
            if (init == Init.MISMATCH) {
                return status.state() == RagStatus.State.INDEXING_STOPPED ? Cycle.STOPPED : Cycle.NOT_READY;
            }
        }

        lastBatchFull = false;
        ledgerChanges = 0;
        droppedPoints.clear();
        RagProperties.Indexing cfg = properties.indexing();
        // 이미지 쪽만 쉬는 중이면 이미지 할 일을 가져오지 않는다(텍스트는 계속 — S1)
        boolean imagesActive = cfg.images() && !now.isBefore(imagePausedUntil);
        try {
            List<Task> tasks = ledger.due(now, cfg.batchSize(), imagesActive ? cfg.imageBatchSize() : 0,
                    properties.maxAttempts(), cfg.images());
            lastDue = tasks.size();
            if (tasks.isEmpty()) {
                healthy();
                return Cycle.IDLE;
            }
            process(tasks, imagesActive);
        } catch (DependencyDown e) {
            if (e.dimensionMismatch) {
                status.restart();
                dimensionMismatch(e.getMessage());
            } else {
                if (e.reinitialize) {
                    status.restart();
                }
                pause(e.getMessage(), true);
            }
            return status.state() == RagStatus.State.INDEXING_STOPPED ? Cycle.STOPPED : Cycle.DEPENDENCY_DOWN;
        } catch (DataAccessException e) {
            pause("postgres " + e.getClass().getSimpleName(), true);
            return Cycle.DEPENDENCY_DOWN;
        }
        healthy();
        return Cycle.WORKED;
    }

    /** 임베딩 health → 차원 확인 → 컬렉션·alias·payload 인덱스 준비. */
    private Init initialize() {
        EmbeddingClient.Health h = embedding.health();
        if (!h.ready() || h.textDim() == null || h.clipDim() == null || h.textModel() == null || h.textModel().isBlank()) {
            return Init.NOT_READY;   // 모델 이름이 없으면 장부에 기록할 수 없다 — 준비 안 됨으로 본다
        }
        Map<String, Integer> wanted = Map.of(QdrantClient.TEXT, h.textDim(),
                QdrantClient.FRAME, h.clipDim(), QdrantClient.PERSON, h.clipDim());
        Optional<String> target = qdrant.aliasTarget();
        String collection = target.orElse(qdrant.alias() + "_v1");
        Optional<CollectionInfo> existing = qdrant.collection(collection);
        if (existing.isPresent() && !existing.get().vectorSizes().equals(wanted)) {
            dimensionMismatch("embedding dims " + wanted + " differ from Qdrant collection " + collection + " "
                    + existing.get().vectorSizes());
            return Init.MISMATCH;
        }
        if (existing.isEmpty()) {
            // 만들기 전에 리셋 — 생성 뒤 리셋이 실패하면 다음 초기화는 컬렉션이 있어 리셋을 건너뛴다
            int reset = ledger.resetAll();
            if (reset > 0) {
                log.warn("RAG index: Qdrant collection {} was missing but the ledger had {} rows (Qdrant data lost?)"
                        + " — every event will be re-indexed", collection, reset);
            }
            qdrant.createCollection(collection, wanted);
            log.info("RAG index: created Qdrant collection {}", collection);
        } else {
            qdrant.ensurePayloadIndexes(collection);
        }
        if (target.isEmpty()) {
            qdrant.pointAliasTo(collection);
        }
        textModel = h.textModel();
        textDim = h.textDim();
        imageModel = h.clipModel() == null || h.clipModel().isBlank() ? "unknown-clip" : h.clipModel();
        clipDim = h.clipDim();
        status.ready();
        log.info("RAG index ready: alias={} collection={} text={} ({}d) clip={} ({}d)", qdrant.alias(), collection,
                h.textModel(), h.textDim(), h.clipModel(), h.clipDim());
        return Init.READY;
    }

    /**
     * 렌더링 → (배치) 텍스트 임베딩 → 이미지 임베딩(이벤트별) → <b>이벤트당 Qdrant 쓰기 1회</b> → 장부. 의존 장애면 {@link DependencyDown}.
     * 같은 이벤트의 text 와 image 를 따로 쓰면, 포인트가 없을 때 두 번째 upsert 가 첫 번째 벡터를 지운다(upsert = 포인트 교체, 7절)
     * → 이번 사이클에 준비된 벡터를 이벤트별로 모아 한 번에 쓴다. 이미지 단계가 의존 장애로 멈추면 그때까지 준비한 텍스트·이미지를
     * 쓰고 <b>이미지 쪽만</b> 쉰다(텍스트 인덱싱은 계속 — 결정 22·V13 의 "이미지가 텍스트를 막지 않음").
     * text·image 는 각자 상한(batch-size / image-batch-size)만큼만 처리한다 — due 는 두 limit 의 합집합을 준다. 남으면 이어 붙인다.
     */
    private void process(List<Task> tasks, boolean imagesActive) {
        RagProperties.Indexing cfg = properties.indexing();
        List<Prepared> toEmbed = new ArrayList<>();
        Set<String> loaded = new HashSet<>();
        Set<String> gone = new HashSet<>();
        int textTaken = 0;
        for (Task task : tasks) {
            if (!task.needsText()) {
                continue;   // 이미지 할 일만 있는 이벤트(텍스트는 끝났거나 텍스트 쪽 backoff·포기 중)
            }
            if (textTaken >= cfg.batchSize()) {
                lastBatchFull = true;   // 다른 쪽 limit 으로 들어온 텍스트 할 일 — 다음 사이클
                continue;
            }
            textTaken++;
            Optional<RenderInput> input = inputs.load(task.eventId());   // DB 오류는 사이클 전체가 쉰다
            if (input.isEmpty()) {
                gone.add(task.eventId());   // 그 사이 사라진 이벤트
                continue;
            }
            loaded.add(task.eventId());
            Rendered rendered;
            try {
                rendered = renderer.render(input.get());
            } catch (RuntimeException e) {
                // 렌더러는 순수 코드 — 여기서 나는 예외는 그 이벤트의 데이터 탓이다. 배치 전체를 멈추지 않는다
                eventFailed(task, "render failed: " + e.getClass().getSimpleName());
                continue;
            }
            long version = input.get().profileVersion();
            if (task.pointExists() && rendered.hash().equals(task.textHash())
                    && Objects.equals(task.textModel(), textModel)) {
                // 같은 문장·같은 모델의 벡터가 이미 그 포인트에 있다 → 재임베딩 생략
                if (ledger.markTextIndexed(task.eventId(), rendered.hash(), version, textModel, task.textGeneration(),
                        clock.instant())) {
                    ledgerChanges++;
                    metrics.indexing(com.spatialcam.server.metrics.AppMetrics.IndexingResult.TEXT_INDEXED);
                }
                continue;
            }
            toEmbed.add(new Prepared(task, rendered, version));
        }
        if (textTaken >= cfg.batchSize()) {
            lastBatchFull = true;
        }
        Map<Task, TextVector> text = new LinkedHashMap<>();
        if (!toEmbed.isEmpty()) {
            embed(toEmbed).forEach((p, v) -> text.put(p.task(), new TextVector(p, v)));
        }
        ImageStage stage;
        try {
            stage = imagesActive ? images(tasks, loaded, gone) : ImageStage.NONE;
        } catch (DependencyDown mismatch) {
            write(text, Map.of());   // CLIP 차원 불일치(전역) — 이미 준비한 텍스트는 버리지 않는다
            throw mismatch;
        }
        write(text, stage.vectors());   // 멈추기 전까지 준비한 이미지도 같이(S1)
        if (stage.downReason() != null) {
            imagePause(stage.downReason());
        } else if (stage.ran()) {
            imageHealthy();
        }
    }

    /** 배치 임베딩. 배치가 실패하면 한 건씩 다시 보내 누구 탓인지(혹은 서비스 전체 문제인지) 가린다. */
    private Map<Prepared, float[]> embed(List<Prepared> batch) {
        Map<Prepared, float[]> out = new LinkedHashMap<>();
        Outcomes outcomes = new Outcomes();
        try {
            EmbeddingClient.Vectors v = embedding.embedPassages(batch.stream().map(p -> p.rendered.sentence()).toList());
            noteModel(v);
            for (int i = 0; i < batch.size(); i++) {
                out.put(batch.get(i), checkDim(v.vectors().get(i)));
            }
            return out;
        } catch (RagDependencyException e) {
            Kind kind = IndexingFailures.classify(e);
            if (kind == Kind.DEPENDENCY || kind == Kind.REINITIALIZE) {
                throw new DependencyDown(e.getMessage());
            }
            if (batch.size() == 1) {
                outcomes.failed(batch.get(0).task, kind, e.getMessage(), this::eventFailed);
                outcomes.settle();
                return out;
            }
        }
        for (Prepared p : batch) {
            try {
                EmbeddingClient.Vectors v = embedding.embedPassages(List.of(p.rendered.sentence()));
                noteModel(v);
                out.put(p, checkDim(v.vectors().get(0)));
                outcomes.succeeded();
            } catch (RagDependencyException e) {
                Kind kind = IndexingFailures.classify(e);
                if (kind == Kind.DEPENDENCY || kind == Kind.REINITIALIZE) {
                    throw new DependencyDown(e.getMessage());
                }
                outcomes.failed(p.task, kind, e.getMessage(), this::eventFailed);
            }
        }
        outcomes.settle();
        return out;
    }

    /**
     * 이미지 할 일(대표 프레임이 있는 이벤트, 사이클당 {@code image-batch-size} 개): 스토리지에서 읽기 → JPEG 크기 → person crop 박스
     * ({@link ImageCrop}: 같은 프레임 이벤트·좌표 변환·생략 규칙) → 임베딩 1회(frame + crop). 상한을 넘는 나머지는 다음 사이클로
     * (배치가 꽉 찬 것으로 보고 이어 붙인다).
     * <ul>
     *   <li>스토리지·이미지 임베딩 장애(연결·timeout·5xx·버킷 없음) = 이미지 쪽만 쉰다({@link #imagePause}) — 여기서 멈추고 그때까지
     *       준비한 벡터를 돌려준다. 이벤트를 세지 않는다. 단 <b>같은 이벤트에서 연속 {@value #STALLS_BEFORE_BLAME}번</b> 임베딩이
     *       멈췄는데 서비스 health 는 정상이면 그 이미지가 서비스를 넘어뜨리는 것으로 보고 그 이벤트의 이미지 실패로 센다(무한 정지
     *       방지).</li>
     *   <li>오브젝트 없음·JPEG 아님·크기 상한 초과(413 포함) = 다시 해도 같은 결과 → {@link EventIndexStore#markImageSkipped}.</li>
     *   <li>임베딩 4xx(422 디코딩 불가·박스 거부 등)·해석 불가 응답·500 = 같은 단계 결과 비교({@link Outcomes}): 다른 이미지가
     *       성공했거나 실패가 한 건뿐이면(4xx·해석 불가) 그 이벤트의 이미지 실패, <b>성공 0 + 실패 2건 이상</b>이면 서비스·계약
     *       어긋남으로 보고 이벤트를 세지 않고 이미지 쪽만 쉰다(재검토 S2 — 422 계약 변경 하나로 모든 이미지가 포기되지 않게).
     *       박스가 422 면 박스 없이 한 번 더(frame 만이라도). JPEG 헤더 판독의 예기치 못한 오류는 이벤트 실패(skip 아님).</li>
     *   <li>대표 프레임이 바뀐 이벤트(옛 이미지 벡터가 기록돼 있음)가 skip·실패·crop 없음이면 Qdrant 의 옛 frame·person 벡터를
     *       지운다(재검토 S3) — 못 지우면 기록하지 않고 다음 사이클에 다시.</li>
     *   <li>그 사이 사라진 이벤트는 건너뛴다(삭제된 이벤트의 포인트를 이미지 upsert 로 되살리지 않게).</li>
     * </ul>
     */
    private ImageStage images(List<Task> tasks, Set<String> loaded, Set<String> gone) {
        Map<Task, Map<String, float[]>> out = new LinkedHashMap<>();
        Outcomes outcomes = new Outcomes();
        int taken = 0;
        for (Task task : tasks) {
            if (!task.needsImage()) {
                continue;
            }
            if (taken >= properties.indexing().imageBatchSize()) {
                lastBatchFull = true;   // 이미지 할 일이 더 있다 → 이어 붙인다
                break;
            }
            if (gone.contains(task.eventId())
                    || (!loaded.contains(task.eventId()) && inputs.load(task.eventId()).isEmpty())) {
                continue;
            }
            if (task.keyframeKey() == null) {
                // 클립에 대표 프레임이 없음(늦은 이벤트, 엣지 설계) — 저장소를 읽지 않고 확정 skip. 장부 쓰기뿐이라 배치 수에 세지 않는다
                skipImage(task, "keyframe-absent");
                continue;
            }
            taken++;
            Optional<byte[]> jpeg;
            try {
                jpeg = storage.read(task.keyframeKey());
            } catch (ObjectStorageException e) {
                return finish(out, outcomes, "object storage read failed (" + causeName(e) + ")");
            }
            if (jpeg.isEmpty()) {
                skipImage(task, "keyframe-missing");
                continue;
            }
            if (jpeg.get().length > MAX_KEYFRAME_BYTES) {
                skipImage(task, "keyframe-too-large");   // 임베딩 서비스 상한(413)에 보내지 않는다
                continue;
            }
            Optional<ImageCrop.Size> size;
            try {
                size = ImageCrop.jpegSize(jpeg.get());
            } catch (RuntimeException e) {
                imageFailed(task, "jpeg header " + e.getClass().getSimpleName());
                continue;
            }
            if (size.isEmpty()) {
                skipImage(task, "keyframe-unreadable");
                continue;
            }
            List<int[]> boxes = cropBox(task, size.get()).map(b -> List.of(b.toArray())).orElse(List.of());
            try {
                EmbeddingClient.ImageVectors v = embedImage(task, jpeg.get(), boxes);
                noteImageModel(v);
                Map<String, float[]> named = new LinkedHashMap<>();
                named.put(QdrantClient.FRAME, checkClipDim(v.frame()));
                if (!v.crops().isEmpty()) {
                    named.put(QdrantClient.PERSON, checkClipDim(v.crops().get(0)));
                }
                out.put(task, named);
                outcomes.succeeded();
                stalls.remove(task.eventId());
            } catch (RagDependencyException e) {
                Kind kind = IndexingFailures.classify(e);
                if (kind == Kind.DEPENDENCY || kind == Kind.REINITIALIZE) {
                    if (!blameStall(task, e.getMessage())) {
                        return finish(out, outcomes, e.getMessage());
                    }
                } else if (isStatus(e, 413)) {
                    skipImage(task, "keyframe-too-large");
                } else {
                    outcomes.failed(task, kind, e.getMessage(), this::imageFailed);
                }
            }
        }
        if (taken >= properties.indexing().imageBatchSize()) {
            lastBatchFull = true;   // 상한만큼 했다 — 더 있을 수 있다(due 의 image limit 과 같은 값)
        }
        return finish(out, outcomes, null);
    }

    /** 이미지 단계 마무리: 모은 이벤트 실패를 판정한다. 모두 실패(서비스 문제)면 이미지 쪽만 쉬는 사유로 바꾼다. */
    private ImageStage finish(Map<Task, Map<String, float[]>> out, Outcomes outcomes, String downReason) {
        try {
            outcomes.settle();
        } catch (DependencyDown serviceWide) {
            if (downReason == null) {
                downReason = serviceWide.getMessage();
            }
        }
        return new ImageStage(out, downReason, true);
    }

    /**
     * 이미지 임베딩의 의존 장애가 같은 이벤트에서 연속으로 났는가. {@value #STALLS_BEFORE_BLAME}번째이고 서비스 health 가 정상이면
     * 그 이벤트의 이미지 실패로 세고 true(이미지 쪽을 쉬지 않고 다음 이벤트로). 아니면 false(쉰다).
     */
    private boolean blameStall(Task task, String reason) {
        if (stalls.size() >= MAX_STALL_ENTRIES && !stalls.containsKey(task.eventId())) {
            stalls.clear();
        }
        int n = stalls.merge(task.eventId(), 1, Integer::sum);
        if (n < STALLS_BEFORE_BLAME || !embeddingReady()) {
            return false;
        }
        stalls.remove(task.eventId());
        imageFailed(task, reason + " (stalled " + STALLS_BEFORE_BLAME + " times while the service is up)");
        return true;
    }

    private boolean embeddingReady() {
        try {
            return embedding.health().ready();
        } catch (RagDependencyException e) {
            return false;
        }
    }

    /** 이미지 임베딩. 박스가 422 로 거부되면 박스 없이 한 번 더 — frame 벡터라도 얻는다(박스 좌표만의 문제일 수 있다, N2). */
    private EmbeddingClient.ImageVectors embedImage(Task task, byte[] jpeg, List<int[]> boxes) {
        try {
            return embedding.embedImage(jpeg, boxes);
        } catch (RagDependencyException e) {
            if (boxes.isEmpty() || !isStatus(e, 422)) {
                throw e;
            }
            log.debug("RAG image indexing: crop of event {} rejected (422), retrying with the frame only", task.eventId());
            return embedding.embedImage(jpeg, List.of());
        }
    }

    private static boolean isStatus(RagDependencyException e, int status) {
        return e.reason() == RagDependencyException.Reason.HTTP_STATUS && e.status() == status;
    }

    private static String causeName(Exception e) {
        return e.getCause() == null ? e.getClass().getSimpleName() : e.getCause().getClass().getSimpleName();
    }

    /** person crop 박스 — 설정이 켜져 있고, 대표 프레임과 box 가 같은 프레임인 이벤트이고, 좌표를 믿을 수 있을 때만. */
    private Optional<ImageCrop.Box> cropBox(Task task, ImageCrop.Size keyframe) {
        if (!properties.indexing().personCrop() || !ImageCrop.sameFrame(task.type(), task.phase(), task.transitEnd())) {
            return Optional.empty();
        }
        return ImageCrop.personBox(task.box(), task.frameWidth(), task.frameHeight(), keyframe);
    }

    /**
     * 이벤트별 Qdrant 쓰기 1회(포인트가 있으면 update_vectors, 없으면 upsert) → 성공하면 장부(text·image 각각). 쓰기 실패는 같은
     * 단계 결과 비교로 판정한다. text·image 를 <b>함께</b> 쓰다 거부되면 텍스트만 다시 써서 원인 쪽을 가린다(S8): 텍스트만 되면
     * 이미지 벡터 탓(image_attempts), 텍스트만으로도 거부되면 텍스트(포인트) 쪽 탓(attempts). 한쪽만 쓰던 이벤트는 그쪽 탓.
     * <p>예외(의도): 이 단계에서 성공 0 + 실패 2건 이상이면 {@link Outcomes} 가 Qdrant 전체 문제로 보고 <b>워커 전체</b>를 쉰다 — 이미지만
     * 쓰던 이벤트들이었어도 마찬가지다. 쓰기 거부가 여러 건 동시에 나면 이미지 벡터가 아니라 컬렉션·계약 쪽 문제일 가능성이 커서
     * (텍스트 쓰기도 같은 컬렉션) 이미지 쪽만 쉬게 하지 않는다.
     */
    private void write(Map<Task, TextVector> text, Map<Task, Map<String, float[]>> images) {
        Set<Task> all = new LinkedHashSet<>(text.keySet());
        all.addAll(images.keySet());
        if (all.isEmpty()) {
            return;
        }
        Outcomes outcomes = new Outcomes();
        for (Task task : all) {
            TextVector t = text.get(task);
            Map<String, float[]> image = images.get(task);
            Map<String, float[]> named = new LinkedHashMap<>();
            if (t != null) {
                named.put(QdrantClient.TEXT, t.vector());
            }
            if (image != null) {
                named.putAll(image);
            }
            if (t != null && task.textHash() != null) {
                // 쓰기 전에 옛 hash 를 비운다(SF-1): 쓰기 결과가 불확실해져도 다음 사이클이 "같은 문장" 으로 건너뛰지 못하게.
                // DB 오류면 쓰기 전에 사이클 전체가 쉰다(장부와 Qdrant 가 어긋나지 않음)
                ledger.invalidateTextBeforeWrite(task.eventId(), task.textGeneration());
            }
            try {
                put(task, named);
                outcomes.succeeded();
                recordWritten(task, t, image);
            } catch (RagDependencyException e) {
                throwIfDependency(e);
                if (t == null || image == null) {
                    outcomes.failed(task, IndexingFailures.classify(e), e.getMessage(),
                            t != null ? this::eventFailed : this::imageFailed);
                    continue;
                }
                try {
                    put(task, Map.of(QdrantClient.TEXT, t.vector()));
                    outcomes.succeeded();
                    recordWritten(task, t, null);
                    imageFailed(task, "image vectors rejected: " + e.getMessage());
                } catch (RagDependencyException textOnly) {
                    throwIfDependency(textOnly);
                    outcomes.failed(task, IndexingFailures.classify(textOnly), textOnly.getMessage(), this::eventFailed);
                }
            }
        }
        outcomes.settle();
    }

    /** 포인트가 있으면 update_vectors, 없으면 upsert. 장부는 "있음" 인데 Qdrant 에 없으면 장부를 비우고 새로 만든다(실패 아님). */
    private void put(Task task, Map<String, float[]> named) {
        // 이번 사이클에 포인트를 지웠다면 update_vectors 의 PointNotFound → resetPoint 가 포기한 text 를 되살린다 → 바로 upsert
        if (!task.pointExists() || droppedPoints.contains(task.eventId())) {
            qdrant.upsert(point(task), named);
            return;
        }
        try {
            qdrant.updateVectors(task.eventId(), named);
        } catch (RagDependencyException.PointNotFound gone) {
            // 볼륨 유실·재구축 — 이번에 쓰지 않은 쪽(text 나 image)은 리셋으로 다시 할 일이 된다
            ledger.resetPoint(task.eventId());
            qdrant.upsert(point(task), named);
        }
    }

    private void recordWritten(Task task, TextVector t, Map<String, float[]> image) {
        Instant now = clock.instant();
        if (t != null) {
            if (ledger.markTextIndexed(task.eventId(), t.prepared().rendered.hash(), t.prepared().profileVersion,
                    textModel, task.textGeneration(), now)) {
                ledgerChanges++;
                metrics.indexing(com.spatialcam.server.metrics.AppMetrics.IndexingResult.TEXT_INDEXED);
            } else {
                log.debug("RAG index: event {} changed while indexing, will be redone", task.eventId());
            }
        }
        if (image != null) {
            if (task.imageIndexed() && !image.containsKey(QdrantClient.PERSON)
                    && !dropOldImageVectors(task, List.of(QdrantClient.PERSON))) {
                return;   // 옛 person 벡터가 남아 있다 — 기록하지 않고 다음 사이클에 다시(이미지 재임베딩)
            }
            if (ledger.markImageIndexed(task.eventId(), imageModel, task.keyframeAt(), now)) {
                ledgerChanges++;
                metrics.indexing(com.spatialcam.server.metrics.AppMetrics.IndexingResult.IMAGE_INDEXED);
            }
        }
    }

    private static void throwIfDependency(RagDependencyException e) {
        Kind kind = IndexingFailures.classify(e);
        if (kind == Kind.DEPENDENCY) {
            throw new DependencyDown(e.getMessage());
        }
        if (kind == Kind.REINITIALIZE) {
            throw DependencyDown.reinitialize(e.getMessage());
        }
    }

    private static IndexPoint point(Task t) {
        return IndexPoint.of(t.eventId(), t.cameraId(), t.wallTime(), t.type(), t.classId(), t.episodeKey());
    }

    private void noteModel(EmbeddingClient.Vectors v) {
        if (v.model() != null && !v.model().isBlank()) {
            textModel = v.model();
        }
    }

    private void noteImageModel(EmbeddingClient.ImageVectors v) {
        if (v.model() != null && !v.model().isBlank()) {
            imageModel = v.model();
        }
    }

    /** 이미지 벡터 차원 확인 — 텍스트와 같은 차원 불일치 경로(CLIP 모델이 바뀐 것, 이벤트 탓 아님). */
    private float[] checkClipDim(float[] v) {
        if (v.length != clipDim) {
            throw DependencyDown.dimensionMismatch("embedding clip dim changed to " + v.length
                    + " (collection expects " + clipDim + ")");
        }
        return v;
    }

    /** 응답 벡터가 확인해 둔 차원과 다르면 임베딩 모델이 바뀐 것 — 이벤트 탓이 아니다. 차원 불일치로 처리. */
    private float[] checkDim(float[] v) {
        if (v.length != textDim) {
            throw DependencyDown.dimensionMismatch("embedding text dim changed to " + v.length
                    + " (collection expects " + textDim + ")");
        }
        return v;
    }

    // ---------------------------------------------------------------- 실패 기록

    /**
     * 그 이벤트 고유의 실패: attempts + 1, 이벤트별 backoff. 상한에 닿으면 WARN 1회(이후 due 에서 빠진다).
     * <p><b>포기할 때 옛 text 벡터를 지운다</b>(6-3 C 검토 S-2): 다시 렌더링하려던 이벤트(이름 변경·삭제·템플릿 변경)를 포기하면
     * Qdrant 에는 옛 문장의 벡터 — 지운 사람의 이름이 들어간 문장일 수 있다 — 가 남고, 포기한 이벤트는 version 이 다시 올라도 due
     * 에 나오지 않아 영영 안 고쳐진다. 그래서 포기하는 순간 text 벡터를 지우고(이미지 벡터가 없으면 포인트째) 장부의 text 기록을
     * 비운다. Qdrant 가 실패하면 실패도 기록하지 않는다 — 다음 사이클이 다시 시도해 결국 지우거나 성공한다.
     */
    private void eventFailed(Task task, String error) {
        int attempts = task.attempts() + 1;
        Instant next = clock.instant().plus(backoff(attempts));
        if (attempts < properties.maxAttempts()) {
            if (ledger.recordFailure(task.eventId(), error, next, task.textGeneration())) {
                ledgerChanges++;
                metrics.indexing(com.spatialcam.server.metrics.AppMetrics.IndexingResult.FAILED);
            }
            return;
        }
        // 포기: 옛 text 벡터를 먼저 지운다 — 장부의 hash 와 무관하게(Qdrant 쓰기는 됐는데 장부 기록이 실패한 경우도 벡터는 있다).
        // 삭제는 멱등이라 벡터가 없어도 무해하다. 지우기 전에 hash 를 비운다(재검토 S-1, "Qdrant 의 text 를 바꾸는 모든 호출 전에"):
        // 삭제는 됐는데 응답이 유실되거나 giveUpText 가 DB 실패하면 옛 hash 가 남아, 문장이 그 hash 로 돌아왔을 때 다음 사이클이
        // 건너뛰어 "인덱싱됨" 인데 벡터가 없게 된다(검색 누락)
        if (task.textHash() != null) {
            ledger.invalidateTextBeforeWrite(task.eventId(), task.textGeneration());
        }
        try {
            dropTextVector(task);
        } catch (RagDependencyException e) {
            Kind kind = e instanceof RagDependencyException.PointNotFound ? Kind.EVENT : IndexingFailures.classify(e);
            if (kind == Kind.DEPENDENCY || kind == Kind.REINITIALIZE) {
                throw new DependencyDown(e.getMessage());   // 워커 전체가 쉰다 — 이벤트는 세지 않는다
            }
            // 요청 거부 등: 포기를 기록하면 옛 벡터가 영영 남는다 → attempts 를 올리지 않고 backoff 뒤 다시 지운다
            if (dropWarned.size() >= MAX_STALL_ENTRIES) {
                dropWarned.clear();
            }
            if (dropWarned.add(task.eventId())) {
                log.warn("RAG indexing could not drop the old text vector of event {} ({}), retrying with backoff",
                        task.eventId(), e.getMessage());
            }
            if (ledger.postponeText(task.eventId(), "drop failed: " + e.getMessage(), next, task.textGeneration())) {
                ledgerChanges++;
                metrics.indexing(com.spatialcam.server.metrics.AppMetrics.IndexingResult.POSTPONED);
            }
            return;
        }
        // 실패 기록 + text 기록 비우기, 한 문장. 그 사이 태그가 바뀌었으면(세대 불일치) 기록하지 않는다 — 지운 벡터는 새 문장이
        // 다시 만든다(태그 수정이 text_hash 를 비워 포인트 존재 판단도 그에 맞다)
        dropWarned.remove(task.eventId());
        if (ledger.giveUpText(task.eventId(), error, next, task.textGeneration())) {
            ledgerChanges++;
            metrics.indexing(com.spatialcam.server.metrics.AppMetrics.IndexingResult.GAVE_UP);
            log.warn("RAG indexing gave up on event {} after {} attempts: {}", task.eventId(), attempts, error);
        } else {
            // 그 사이 태그가 바뀌었거나 이벤트가 사라짐 — 포기한 게 아니다(새 문장은 새로 시작). 지운 벡터는 새 문장이 다시 만든다
            log.debug("RAG indexing dropped the old text vector of event {}; the give-up was superseded", task.eventId());
        }
    }

    /**
     * 포기하는 이벤트의 옛 text 벡터 삭제 — 이미지 벡터가 있으면 text 만, 없으면 포인트째(같은 사이클의 이미지 쓰기는
     * {@link #droppedPoints} 로 upsert). 없는 포인트·벡터도 성공.
     */
    private void dropTextVector(Task task) {
        if (task.imageIndexed()) {
            qdrant.deleteVectors(task.eventId(), List.of(QdrantClient.TEXT));
        } else {
            qdrant.delete(task.eventId());
            droppedPoints.add(task.eventId());
        }
    }

    /** 그 이벤트의 <b>이미지</b> 고유 실패: image_attempts + 1, 이미지 backoff(V13 — 텍스트 작업은 막지 않는다). 상한이면 WARN 1회. */
    private void imageFailed(Task task, String error) {
        if (!dropOldImageVectors(task, IMAGE_VECTORS)) {
            return;
        }
        int attempts = task.imageAttempts() + 1;
        if (ledger.recordImageFailure(task.eventId(), error, task.keyframeAt(),
                clock.instant().plus(backoff(attempts)))) {
            ledgerChanges++;
        }
        if (attempts >= properties.maxAttempts()) {
            log.warn("RAG image indexing gave up on event {} after {} attempts: {}", task.eventId(), attempts, error);
        }
    }

    /** 이미지를 만들지 않기로 확정(다시 해도 같은 결과). 텍스트는 계속 인덱싱된다. */
    private void skipImage(Task task, String reason) {
        if (!dropOldImageVectors(task, IMAGE_VECTORS)) {
            return;
        }
        if (ledger.markImageSkipped(task.eventId(), reason, task.keyframeAt())) {
            ledgerChanges++;
            metrics.indexing(com.spatialcam.server.metrics.AppMetrics.IndexingResult.IMAGE_SKIPPED);
        }
        log.info("RAG image indexing skipped event {}: {}", task.eventId(), reason);
    }

    /** 의존 장애: 워커 전체가 쉰다(지수 backoff, 상한 retryMax). 연속 장애의 첫 번째만 WARN(logFirst 일 때). */
    private void pause(String reason, boolean logFirst) {
        dependencyFailures++;
        Duration wait = backoff(dependencyFailures);
        pausedUntil = clock.instant().plus(wait);
        if (dependencyFailures == 1 && logFirst) {
            log.warn("RAG indexing paused: {} (retrying with backoff, events are not counted as failed)", reason);
        } else {
            log.debug("RAG indexing still paused ({}): {}, next try in {}", dependencyFailures, reason, wait);
        }
    }

    /**
     * 옛 대표 프레임의 이미지 벡터가 기록돼 있으면(task.imageIndexed — 클립 재전송) Qdrant 에서 그 이름의 벡터를 지운다. 새 프레임의
     * 결과(skip·실패·crop 없음)와 맞지 않는 옛 벡터가 검색에 남지 않게(재검토 S3). 옛 벡터가 없으면 아무것도 하지 않는다.
     *
     * @return 지웠거나 지울 것이 없으면 true. Qdrant 오류면 false — 호출한 쪽은 장부를 기록하지 않고 다음 사이클에 다시 한다
     *         (장부의 옛 인덱싱 기록이 남아 있으므로 이 판단도 다시 된다)
     */
    private boolean dropOldImageVectors(Task task, List<String> names) {
        if (!task.imageIndexed()) {
            return true;
        }
        try {
            qdrant.deleteVectors(task.eventId(), names);
            return true;
        } catch (RagDependencyException e) {
            log.debug("RAG image indexing: could not drop old image vectors of event {}: {}", task.eventId(),
                    e.getMessage());
            return false;
        }
    }

    /**
     * 이미지 쪽 의존 장애(스토리지·이미지 임베딩): 이미지 단계만 쉰다(지수 backoff, 상한 retryMax) — 텍스트 사이클은 계속 돈다.
     * 연속 장애의 첫 번째만 WARN. 이벤트를 세지 않는다.
     */
    private void imagePause(String reason) {
        imageDependencyFailures++;
        Duration wait = backoff(imageDependencyFailures);
        imagePausedUntil = clock.instant().plus(wait);
        if (imageDependencyFailures == 1) {
            log.warn("RAG image indexing paused: {} (text indexing continues; images retried with backoff,"
                    + " events are not counted as failed)", reason);
        } else {
            log.debug("RAG image indexing still paused ({}): {}, next try in {}", imageDependencyFailures, reason, wait);
        }
    }

    private void imageHealthy() {
        if (imageDependencyFailures > 0) {
            log.info("RAG image indexing resumed after {} paused cycles", imageDependencyFailures);
        }
        imageDependencyFailures = 0;
        imagePausedUntil = Instant.MIN;
    }

    /**
     * 차원 불일치: 매번 ERROR, 장애처럼 쉬다가 연속 상한에 닿으면 RAG 를 끈다. 이벤트는 실패로 기록하지 않는다.
     * 연속 횟수는 사이클이 정상으로 끝나야(IDLE / WORKED) 0 으로 돌아간다 — 초기화만 통과하고 임베딩에서 다시 어긋나는
     * 서비스도 "연속" 으로 센다.
     */
    private void dimensionMismatch(String reason) {
        dimensionMismatches++;
        int max = properties.indexing().maxDimensionMismatches();
        log.error("RAG embedding dimension mismatch ({}/{}): {} — fix the embedding model or rebuild the index"
                + " (rag_design 9.5)", dimensionMismatches, max, reason);
        if (dimensionMismatches >= max) {
            status.stopIndexing("gave up after " + dimensionMismatches + " consecutive dimension mismatches: " + reason);
            log.error("RAG indexing stopped (server and search keep running, new events stay unindexed): {}",
                    status.stoppedReason());
            return;
        }
        pause(reason, false);
    }

    /** 사이클이 정상으로 끝났다 — 장애·차원 불일치 연속 횟수를 지운다. */
    private void healthy() {
        if (dependencyFailures > 0) {
            log.info("RAG indexing resumed after {} paused cycles", dependencyFailures);
        }
        dependencyFailures = 0;
        dimensionMismatches = 0;
        pausedUntil = Instant.MIN;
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

    /** 테스트·진단용. */
    Instant imagePausedUntil() {
        return imagePausedUntil;
    }

    /** 실행한 사이클 수 — 테스트·진단용. */
    int cyclesRun() {
        return cyclesRun.get();
    }

    /**
     * 테스트·진단용: 워커 스레드에서 확인한다 — 지금 도는 사이클이 없고(단일 스레드라 이 확인이 도는 동안은 없다) 맡겨 둔 wake 도
     * 없는가. true 면 다음 sweep 전까지 더 도는 사이클이 없다(이어 붙이기·간격 뒤 wake 모두 wakePending 으로 드러난다).
     * <p><b>워커 스레드에서 부르지 말 것</b> — 단일 스레드라 자기가 넣은 확인 작업을 자기가 기다리게 되어 10 s 뒤
     * TimeoutException 으로 끝난다.
     */
    boolean settled() throws Exception {
        ScheduledExecutorService ex = executor;
        return ex != null && ex.submit(() -> !wakePending.get()).get(10, TimeUnit.SECONDS);
    }

    // ---------------------------------------------------------------- 보조 타입

    private record Prepared(Task task, Rendered rendered, long profileVersion) {
    }

    private record TextVector(Prepared prepared, float[] vector) {
    }

    /** 이미지 단계 결과: 준비된 벡터, 이미지 쪽만 쉬어야 하는 사유(없으면 null), 단계가 돌았는가. */
    private record ImageStage(Map<Task, Map<String, float[]>> vectors, String downReason, boolean ran) {
        static final ImageStage NONE = new ImageStage(Map.of(), null, false);
    }

    /** 의존 장애(또는 차원 불일치)로 이 사이클을 멈춘다. 이미 처리한 이벤트의 기록은 남는다. */
    private static final class DependencyDown extends RuntimeException {

        final boolean reinitialize;
        final boolean dimensionMismatch;

        DependencyDown(String message) {
            this(message, false, false);
        }

        private DependencyDown(String message, boolean reinitialize, boolean dimensionMismatch) {
            super(message, null, false, false);
            this.reinitialize = reinitialize;
            this.dimensionMismatch = dimensionMismatch;
        }

        static DependencyDown reinitialize(String message) {
            return new DependencyDown(message, true, false);
        }

        static DependencyDown dimensionMismatch(String message) {
            return new DependencyDown(message, true, true);
        }
    }

    /**
     * 한 단계(임베딩 / Qdrant 쓰기)의 이벤트별 결과를 모았다가 판정한다:
     * <ul>
     *   <li>다른 이벤트가 성공했다 → 서비스는 살아 있다 → 실패한 이벤트들은 그 이벤트 탓(각자의 기록 방법으로).</li>
     *   <li>아무도 성공하지 못했고 2건 이상 실패 → 서비스 전체 문제 → 장애(세지 않음).</li>
     *   <li>한 건뿐이고 실패 → 4xx·해석 불가면 그 이벤트 탓, 500 이면 비교할 대상이 없어 장애.</li>
     * </ul>
     */
    private static final class Outcomes {

        private record Failure(String error, BiConsumer<Task, String> record) {
        }

        private final Map<Task, Failure> failed = new LinkedHashMap<>();
        private boolean anySuspect;
        private boolean anySuccess;

        /** @param record 이벤트 탓으로 판정되면 적는 곳 — 텍스트(attempts) / 이미지(image_attempts) */
        void failed(Task task, Kind kind, String error, BiConsumer<Task, String> record) {
            failed.put(task, new Failure(error, record));
            anySuspect |= kind == Kind.SUSPECT;
        }

        void succeeded() {
            anySuccess = true;
        }

        void settle() {
            if (failed.isEmpty()) {
                return;
            }
            String first = failed.values().iterator().next().error();
            if (!anySuccess && failed.size() >= 2) {
                throw new DependencyDown(first + " (all " + failed.size() + " events failed — service-wide problem)");
            }
            if (!anySuccess && anySuspect) {
                throw new DependencyDown(first);
            }
            failed.forEach((task, f) -> f.record().accept(task, f.error()));
        }
    }

}
