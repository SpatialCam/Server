package com.spatialcam.server.search;

/**
 * 인덱싱 실패를 "의존 서비스 장애" 와 "그 이벤트 고유의 실패" 로 가른다 (사용자 결정: 재시도 최대 5번).
 *
 * <p>왜 가르는가: 임베딩·Qdrant 가 30분 내려가 있는 동안의 실패를 이벤트별 attempts 로 세면, 장애 한 번에 대기 중인 모든
 * 이벤트가 5번을 채워 영구 포기된다. 그래서 장애는 <b>워커 전체가 쉬고</b>(전역 backoff, 이벤트 attempts 그대로) 복구되면
 * 그대로 이어 가고, 그 이벤트의 입력 때문에 나는 실패만 attempts 를 올린다.
 *
 * <table>
 *   <caption>분류 규칙</caption>
 *   <tr><th>원인</th><th>분류</th></tr>
 *   <tr><td>연결 실패·timeout (IO)</td><td>{@link Kind#DEPENDENCY}</td></tr>
 *   <tr><td>HTTP 502 / 503 / 504, 그 밖의 5xx(500 제외)</td><td>DEPENDENCY — 게이트웨이·준비 안 됨(모델 로드 중 503)</td></tr>
 *   <tr><td>HTTP 408 / 429</td><td>DEPENDENCY — 시간 초과·과부하</td></tr>
 *   <tr><td>HTTP 401 / 403</td><td>DEPENDENCY — API key 설정 문제, 이벤트 탓이 아니다</td></tr>
 *   <tr><td>HTTP 404 (임베딩 서비스)</td><td>DEPENDENCY — 주소 설정 문제</td></tr>
 *   <tr><td>HTTP 404 (Qdrant, 포인트 없음 외)</td><td>{@link Kind#REINITIALIZE} — 컬렉션·alias 가 사라짐, 다시 만든다</td></tr>
 *   <tr><td>HTTP 500</td><td>{@link Kind#SUSPECT}</td></tr>
 *   <tr><td>HTTP 400 / 413 / 422 등 나머지 4xx</td><td>{@link Kind#EVENT} — 입력 거부</td></tr>
 *   <tr><td>해석 불가 응답 (MALFORMED)</td><td>EVENT</td></tr>
 * </table>
 * SUSPECT·EVENT 는 이 분류만으로 attempts 를 올리지 않는다. 워커가 같은 단계(임베딩 / Qdrant 쓰기)의 결과를 모아 판정한다:
 * 다른 이벤트가 성공했으면 실패한 이벤트 탓, 아무도 성공하지 못했고 2건 이상 실패했으면 서비스 전체 문제(장애 — 스키마
 * 불일치 422·프록시가 준 HTML·벡터 이름 불일치 400 등으로 대기 이벤트가 전부 포기되지 않게), 한 건뿐이면 EVENT 는 그 이벤트
 * 탓·SUSPECT 는 장애. 배치 임베딩이 실패하면 한 건씩 다시 보내 이 판정을 한다.
 * 포인트 없음({@link RagDependencyException.PointNotFound})은 실패로 세지 않는다 — 워커가 장부를 리셋하고 바로 upsert 한다.
 * 임베딩 차원 불일치는 이 분류 밖이다 — 워커가 장애처럼 쉬다가 연속 상한에서 RAG 를 끈다.
 */
final class IndexingFailures {

    enum Kind {
        /** 의존 서비스 장애 — 워커 전체 backoff, 이벤트 attempts 그대로. */
        DEPENDENCY,
        /** Qdrant 컬렉션·alias 가 없음 — 장애처럼 쉬고, 다음 사이클에 초기화(컬렉션·alias 생성)부터 다시. */
        REINITIALIZE,
        /** 이 이벤트만의 문제인지 서비스 장애인지 아직 모름 (HTTP 500). 혼자면 장애로 본다. */
        SUSPECT,
        /** 그 이벤트의 입력 탓으로 보이는 실패. 같은 단계의 다른 이벤트가 전부(2건 이상) 같이 실패하면 장애로 바뀐다. */
        EVENT
    }

    private IndexingFailures() {
    }

    static Kind classify(RagDependencyException e) {
        if (e instanceof RagDependencyException.PointNotFound) {
            throw new IllegalArgumentException("PointNotFound is handled by resetting the point, not classified");
        }
        return switch (e.reason()) {
            case IO -> Kind.DEPENDENCY;
            case MALFORMED -> Kind.EVENT;
            case HTTP_STATUS -> byStatus(e.service(), e.status());
        };
    }

    private static Kind byStatus(String service, int status) {
        if (status == 500) {
            return Kind.SUSPECT;
        }
        if (status >= 500 || status == 408 || status == 429 || status == 401 || status == 403) {
            return Kind.DEPENDENCY;
        }
        if (status == 404) {
            return QdrantClient.SERVICE.equals(service) ? Kind.REINITIALIZE : Kind.DEPENDENCY;
        }
        if (status >= 400) {
            return Kind.EVENT;
        }
        // 2xx/3xx 가 오류로 올 일은 없다(redirect 는 따라가지 않으므로 3xx 는 설정 문제) — 이벤트 탓으로 보지 않는다
        return Kind.DEPENDENCY;
    }
}
