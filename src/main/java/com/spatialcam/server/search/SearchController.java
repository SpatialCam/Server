package com.spatialcam.server.search;

import java.net.URI;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;

import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonUnwrapped;
import com.spatialcam.server.auth.CurrentUser;
import com.spatialcam.server.common.InvalidRequestException;
import com.spatialcam.server.event.EventController.EventView;

import lombok.RequiredArgsConstructor;

/**
 * {@code POST /api/search} — 자연어 검색 (REQ-03, rag_design 11절). USER 만(운영자는 얼굴·이름 데이터에 접근하지 않는다),
 * 쿠키 인증이면 CSRF 토큰 필요(기존 규칙).
 *
 * <p>RAG 가 꺼져 있어도 이 컨트롤러는 항상 있다(결정 B): 꺼짐(rag.enabled=false)과 그 요청의 임베딩·Qdrant 실패는 503
 * ProblemDetail 이고, 대시보드가 검색 UI 를 숨길 수 있게 type 으로 구분한다({@link #DISABLED_TYPE} / {@link #UNAVAILABLE_TYPE}).
 * detail 은 고정 문구(내부 서비스 이름·원인은 서버 WARN 로그에만).
 *
 * <p>한계: 요청 본문 크기 제한은 6-4(nginx).
 */
@RestController
@RequestMapping("/api/search")
@RequiredArgsConstructor
public class SearchController {

    /** 꺼짐: rag.enabled=false 일 때만 — 설정을 바꾸기 전엔 그대로. */
    public static final URI DISABLED_TYPE = URI.create("urn:spatialcam:problem:search-disabled");
    /**
     * 이 요청만 실패: 의미 검색의 임베딩·Qdrant 호출이 실패(장애, 컬렉션 준비 전, 질의 벡터 차원 불일치). 인덱서 상태로는 내지 않는다
     * — 필터만 질의는 Postgres 라 계속 되고, 다음 요청은 다시 시도한다.
     */
    public static final URI UNAVAILABLE_TYPE = URI.create("urn:spatialcam:problem:search-unavailable");

    private final SearchService search;

    /**
     * {@code GET /api/search/status} 응답 — 화면이 검색 UI 를 보일지 정한다(조건 없는 질의로 탐침하지 않게).
     *
     * @param enabled 검색 기능이 켜져 있다(spatialcam.rag.enabled). false 면 POST 는 503 search-disabled.
     *                인덱서 상태(준비 중·멈춤)는 내보내지 않는다 — 상태로 검색을 막지 않는 원칙(rag_design 2절 22번)과 같게,
     *                켜져 있으면 요청마다 시도하고 그 요청이 실패하면 503 search-unavailable 이다
     */
    public record SearchStatus(boolean enabled) {
    }

    /** USER 전용(검색과 같은 권한), 부작용 없음, 의존 서비스를 부르지 않는다. */
    @GetMapping("/status")
    public SearchStatus status() {
        return new SearchStatus(search.enabled());
    }

    /**
     * @param query         검색어 (1~200자)
     * @param referenceTime 평가 전용 — spatialcam.rag.eval-mode=true 일 때만, offset 포함 ISO-8601. 대시보드는 보내지 않는다
     * @param ablation      평가 전용 — eval-mode 일 때만(아니면 400). 절제 표의 열: 신호 부분집합·필터 끔·τ′ 끔
     *                      ({@link SearchService.Ablation}). 대시보드는 보내지 않는다
     */
    public record SearchRequest(String query, String referenceTime, SearchService.Ablation ablation) {
    }

    /**
     * @param query       보낸 검색어 그대로
     * @param interpreted 이렇게 해석했다 — 화면이 "어제 · 18–22시로 걸러서 검색함" 처럼 보여 준다
     * @param noMatch     보여 줄 결과 없음 → 화면이 "관련 영상을 찾을 수 없습니다"(에러 아님)
     * @param items       결과 (최대 10, 같은 체류는 하나로 접힘)
     * @param debug       평가 전용 — spatialcam.rag.eval-mode=true 일 때만 있고, 아니면 필드 자체가 없다(운영 응답 모양 무변경).
     *                    대시보드는 읽지 않는다
     */
    public record SearchResponse(String query, Interpreted interpreted, boolean noMatch, List<SearchItem> items,
                                 @JsonInclude(JsonInclude.Include.NON_NULL) Debug debug) {
    }

    /**
     * 평가 전용 정보(6-4 T2 임계 보정의 입력). cosine 값만 — 문장·이름 없음.
     *
     * @param topCosines 임계 판정 <b>전</b> 1위 결과의 신호별 cosine({"text": 0.83, "frame": 0.27}). 의미 검색을 했는데 후보가 없으면
     *                   빈 객체, 의미 검색을 하지 않은 질의(필터만 등 — 임계가 적용되지 않음)는 null
     * @param signals    실제로 물은 신호(["text","frame","person"]). CLIP 질의가 실패하거나 늦으면 ["text"] — 보정 입력에서 그런
     *                   질의를 걸러내는 데 쓴다. 사람 조건에 맞는 이벤트가 없어 묻지 않았으면 [], 의미 검색을 하지 않았으면 null
     */
    public record Debug(Map<String, Double> topCosines, List<String> signals) {
    }

    /**
     * @param from   기간 시작(포함, +09:00), 날짜 조건이 없으면 null
     * @param to     기간 끝(제외), 날짜 조건이 없으면 null
     * @param hours  KST 시 목록(오름차순), 시간대 조건이 없으면 null
     * @param people 사람 조건 — 검색어에서 찾은 등록 이름(질의 순서). 없으면 빈 배열
     * @param peopleMode "ANY"(누구라도) 또는 "ALL"(한 이벤트에 모두 — 이름 2개 이상 + 함께·같이·둘이). 필드 추가만(12-04)
     * @param text   시간 표현을 뺀 의미 문장. 비면 필터만으로 최신순 검색
     * @param types    이벤트 종류 조건 — "FALL"·"LOITERING"·"TRANSIT"·"UNKNOWN_DETECTED" 중. 없으면 빈 배열(필드 추가만, 12-08)
     * @param subjects 주체 조건 — "person"·"cat"·"dog" 중. 없으면 빈 배열
     * @param places   가구 기준 위치 조건(여러 개면 ANY). 없으면 빈 배열
     */
    public record Interpreted(OffsetDateTime from, OffsetDateTime to, List<Integer> hours, List<String> people,
                              String text, String peopleMode, List<String> types, List<String> subjects,
                              List<PlaceView> places) {

        static Interpreted of(ParsedQuery p) {
            return new Interpreted(p.fromKst(), p.toKst(), p.hoursList(), p.people(), p.text(), p.peopleMode().name(),
                    p.types(), p.subjects(), p.places().stream().map(PlaceView::of).toList());
        }
    }

    /**
     * @param classId  가구 COCO id (couch 57, bed 59, chair 56, bench 13, dining table 60, tv 62, refrigerator 72, oven 69, sink 71,
     *                 toilet 61, microwave 68)
     * @param name     서버가 주는 한국어 이름(소파·침대·의자·벤치·식탁·TV·냉장고·오븐·싱크대·변기·전자레인지)
     * @param relation "ON"(위) | "IN_FRONT"(앞) | null(관계 무관) — JSON 에 null 로 나간다
     */
    public record PlaceView(int classId, String name, String relation) {

        static PlaceView of(ParsedQuery.Place p) {
            return new PlaceView(p.classId(), SearchVocabulary.furniture(p.classId())
                    .map(SearchVocabulary.Furniture::name).orElse(null), p.relation());
        }
    }

    /**
     * 결과 하나 = 피드 항목(EventView, 같은 매퍼)의 필드 + 검색 정보. JSON 에서는 평평하게 합쳐진다.
     *
     * @param score      RRF 점수(높을수록 위). 필터만 검색이면 null
     * @param matchedBy  이 결과를 낸 신호 ("text"; 6-2 부터 "frame", "person"). 필터만 검색이면 빈 배열
     * @param episodeKey 접기 키 — 같은 체류의 STARTED·ENDED 는 하나로 접혀 대표 1건만 나온다
     */
    public record SearchItem(@JsonUnwrapped EventView event, Double score, List<String> matchedBy, String episodeKey) {
    }

    @PostMapping
    public SearchResponse search(Authentication auth, @RequestBody(required = false) SearchRequest req) {
        if (req == null) {
            throw new InvalidRequestException("query is required");
        }
        SearchService.Result r = search.search(CurrentUser.id(auth), req.query(), req.referenceTime(), req.ablation());
        ParsedQuery p = r.parsed();
        return new SearchResponse(req.query(),
                Interpreted.of(p),
                r.noMatch(),
                r.items().stream().map(i -> new SearchItem(EventView.from(i.event()), i.score(), i.matchedBy(),
                        i.episodeKey())).toList(),
                search.evalMode() ? new Debug(r.topCosines(), r.signals()) : null);
    }

    @ExceptionHandler(SearchUnavailableException.class)
    ResponseEntity<ProblemDetail> unavailable(SearchUnavailableException e) {
        ProblemDetail pd = ProblemDetail.forStatusAndDetail(HttpStatus.SERVICE_UNAVAILABLE, e.getMessage());
        boolean disabled = e.kind() == SearchUnavailableException.Kind.DISABLED;
        pd.setType(disabled ? DISABLED_TYPE : UNAVAILABLE_TYPE);
        pd.setTitle(disabled ? "Search disabled" : "Search unavailable");
        ResponseEntity.BodyBuilder response = ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE);
        if (e.kind() == SearchUnavailableException.Kind.BUSY) {   // 자리가 곧 빈다 — 언제 다시 올지 알려 준다(본문은 같은 모양)
            response.header(org.springframework.http.HttpHeaders.RETRY_AFTER, Long.toString(QueryGate.RETRY_AFTER_SECONDS));
        }
        return response.body(pd);
    }
}
