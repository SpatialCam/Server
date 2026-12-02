package com.spatialcam.server.search;

/**
 * 검색어 해석 전략(rag_design 8.1, 질의 해석 인터페이스): 검색 서비스는 "질의를 해석한다" 는 역할에만 의존하고, 규칙 파서·(나중의) LLM
 * 해석기는 이 인터페이스의 구현으로 갈아 끼운다 — 새 해석기를 붙여도 SearchService·컨트롤러·REST 계약은 바뀌지 않는다(DIP·OCP,
 * 설계 문서의 AI_Engine 과 같은 원칙).
 *
 * <p><b>계약</b>
 * <ul>
 *   <li>결과는 {@link InterpretationValidator} 의 불변식(V1–V6)을 지킨다 — 어느 구현이든 같은 검사를 받는다.</li>
 *   <li>예외를 던질 수 있다(외부 서비스 장애 등). {@link FallbackQueryInterpreter} 가 받아 규칙 해석으로 대신한다. 규칙 구현은 던지지 않는다.</li>
 *   <li>timeout 은 구현체가 자기 I/O 에 건다(HTTP read timeout) — 호출은 동기다(스레드 풀·취소 없음).</li>
 *   <li>로그·예외 메시지에 질의·이름을 넣지 않는다(12절 — 검색어는 사생활 정보).</li>
 * </ul>
 */
public interface QueryInterpreter {

    Interpretation interpret(QueryContext ctx);
}
