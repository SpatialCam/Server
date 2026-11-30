package com.spatialcam.server.search;

import java.util.concurrent.atomic.AtomicReference;

/**
 * RAG 기능 상태 — 인덱싱 워커가 쓰고, 검색 API(단위 7)가 읽어 준비 안 됐으면 503 을 낸다(결정 B).
 * rag.enabled=false 면 이 bean 자체가 없다(= 꺼짐).
 *
 * <ul>
 *   <li>{@link State#STARTING}: 임베딩 서비스가 아직 준비 안 됐거나(health ready=false·연결 안 됨) Qdrant 컬렉션 확인 전.</li>
 *   <li>{@link State#READY}: 차원 확인·컬렉션/alias 준비 끝 — 인덱싱·검색 가능.</li>
 *   <li>{@link State#DISABLED}: 임베딩 차원이 컬렉션과 다름 등 재시작·재구축 없이는 고쳐지지 않는 문제(결정 A — 기동은 계속,
 *       RAG 만 끈다). 이벤트 수신(REQ-01)과 무관.</li>
 * </ul>
 */
public class RagStatus {

    public enum State { STARTING, READY, DISABLED }

    private final AtomicReference<State> state = new AtomicReference<>(State.STARTING);
    private volatile String disabledReason;

    public State state() {
        return state.get();
    }

    public boolean isReady() {
        return state.get() == State.READY;
    }

    /** 운영·로그용 사유 (사용자에게 보이는 문구 아님). DISABLED 가 아니면 null. */
    public String disabledReason() {
        return disabledReason;
    }

    void ready() {
        state.compareAndSet(State.STARTING, State.READY);
    }

    /** 컬렉션이 사라지는 등 다시 초기화해야 할 때. DISABLED 는 되돌리지 않는다. */
    void restart() {
        state.compareAndSet(State.READY, State.STARTING);
    }

    void disable(String reason) {
        disabledReason = reason;
        state.set(State.DISABLED);
    }
}
