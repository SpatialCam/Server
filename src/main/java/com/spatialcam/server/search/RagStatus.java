package com.spatialcam.server.search;

import java.util.concurrent.atomic.AtomicReference;

/**
 * 인덱서(IndexingWorker) 상태. rag.enabled=false 면 이 bean 자체가 없다.
 *
 * <p><b>검색은 이 상태로 막지 않는다</b>(사용자 결정 2026-11-30): 검색은 요청마다 시도하고, 그 요청에서 임베딩·Qdrant 가
 * 실패하면 그 요청만 503 search-unavailable. 필터만 질의는 Postgres 라 인덱서 상태와 무관하게 된다. 상태는 인덱서 자신의
 * 진행 판단과 운영 진단(로그·사유)에 쓴다.
 *
 * <ul>
 *   <li>{@link State#STARTING}: 임베딩 서비스가 아직 준비 안 됐거나(health ready=false·연결 안 됨) Qdrant 컬렉션 확인 전.</li>
 *   <li>{@link State#READY}: 차원 확인·컬렉션/alias 준비 끝 — 인덱싱 중.</li>
 *   <li>{@link State#INDEXING_STOPPED}: 임베딩 차원 불일치가 연속 상한에 닿아 <b>인덱싱만</b> 멈췄다(이벤트는 미처리로 남는다).
 *       재시작·재구축 전까지 그대로. 이름을 DISABLED 로 두지 않은 이유: 기능 전체가 꺼진 것이 아니라 새 이벤트를 색인에 넣는
 *       일만 멈춘 것이다 — 이미 색인된 이벤트 검색과 필터만 질의는 계속 된다.</li>
 * </ul>
 */
public class RagStatus {

    /** 순서가 지표 값이다(spatialcam.rag.state = ordinal, IndexingWorker) — 새 상태는 끝에 더한다. */
    public enum State { STARTING, READY, INDEXING_STOPPED }

    private final AtomicReference<State> state = new AtomicReference<>(State.STARTING);
    private volatile String stoppedReason;

    public State state() {
        return state.get();
    }

    public boolean isReady() {
        return state.get() == State.READY;
    }

    /** 운영·로그용 사유 (사용자에게 보이는 문구 아님). 인덱싱이 멈추지 않았으면 null. */
    public String stoppedReason() {
        return stoppedReason;
    }

    void ready() {
        state.compareAndSet(State.STARTING, State.READY);
    }

    /** 컬렉션이 사라지는 등 다시 초기화해야 할 때. INDEXING_STOPPED 는 되돌리지 않는다. */
    void restart() {
        state.compareAndSet(State.READY, State.STARTING);
    }

    void stopIndexing(String reason) {
        stoppedReason = reason;
        state.set(State.INDEXING_STOPPED);
    }

    /** 멈춘 인덱싱을 처음부터 다시(재시작과 같은 효과) — 테스트가 공유 컨텍스트를 되돌릴 때. */
    void resume() {
        stoppedReason = null;
        state.set(State.STARTING);
    }
}
