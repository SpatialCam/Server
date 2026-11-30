package com.spatialcam.server.search;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

import com.spatialcam.server.common.InvalidRequestException;
import com.spatialcam.server.event.EventFeedService;
import com.spatialcam.server.event.EventFeedService.EventResult;
import com.spatialcam.server.search.QdrantClient.ScoredPoint;
import com.spatialcam.server.search.QdrantClient.SearchFilter;
import com.spatialcam.server.search.QdrantClient.VectorQuery;

/**
 * 자연어 검색 (REQ-03, rag_design 8.2). 파싱 → 소유 카메라 → (의미 문장이 있으면) 질의 임베딩 + Qdrant → RRF → episode 접기 →
 * 피드와 같은 모양으로 표시 정보. 6-1 범위: text 신호 + 시간 필터 + 카메라 격리 + 접기 + 필터만 질의. 사람 조건·이미지 신호·
 * 임계 보정은 6-2/6-3/6-4.
 *
 * <ul>
 *   <li><b>격리</b>: 카메라 목록은 매 요청 Postgres 에서(클라이언트 입력 아님) → {@link SearchFilter}(카메라 없이는 만들 수
 *       없다). 표시 단계({@link EventFeedService#byIds})가 소유를 한 번 더 확인한다.</li>
 *   <li><b>상태(결정 B)</b>: RAG 가 꺼져 있거나(bean 없음·DISABLED) 준비 중이면 {@link SearchUnavailableException}.
 *       질의 시점의 임베딩·Qdrant 장애도 같은 예외(일시적)로 바꾼다.</li>
 *   <li><b>임계</b>: 보정 전이라 τ = 0 (8.3) — 결과가 있으면 보여 준다. noMatch 는 결과가 비었을 때.</li>
 *   <li><b>개인정보</b>: 검색어 원문·남은 문장은 로그에 남기지 않는다. 길이·해석된 조건 종류·결과 수·지연만(12절).</li>
 * </ul>
 */
@Service
public class SearchService {

    private static final Logger log = LoggerFactory.getLogger(SearchService.class);

    static final int MAX_QUERY_LENGTH = 200;
    /** 화면에 보여 줄 결과 수 N (8.2, 미결 6). */
    static final int RESULT_LIMIT = 10;
    /** 신호별 후보 수 (8.2 — limit 50). 접기 전에 충분히 가져와야 접은 뒤 N 개가 남는다. */
    static final int CANDIDATES = 50;
    /** RRF k (2절 8번). */
    static final int RRF_K = 60;

    /**
     * 검색 응답.
     *
     * @param noMatch 보여 줄 결과가 없다 — 화면이 "관련 영상을 찾을 수 없습니다" 를 띄운다(에러 아님)
     */
    public record Result(ParsedQuery parsed, boolean noMatch, List<Item> items) {
    }

    /**
     * 결과 하나 — 피드 항목 + 검색 정보.
     *
     * @param score      RRF 점수(신호별 순위 합). 필터만 질의면 null
     * @param matchedBy  이 결과를 낸 신호들("text", 6-2 부터 "frame"/"person"). 필터만 질의면 빈 목록
     * @param episodeKey 접기 키 — 같은 체류(STARTED~ENDED)는 하나로 접혀 대표 1건만 나온다
     */
    public record Item(EventResult event, Double score, List<String> matchedBy, String episodeKey) {
    }

    private final QueryParser parser;
    private final SearchStore store;
    private final EventFeedService feed;
    private final RagProperties properties;
    private final ObjectProvider<RagStatus> status;
    private final ObjectProvider<EmbeddingClient> embedding;
    private final ObjectProvider<QdrantClient> qdrant;

    public SearchService(QueryParser parser, SearchStore store, EventFeedService feed, RagProperties properties,
                         ObjectProvider<RagStatus> status, ObjectProvider<EmbeddingClient> embedding,
                         ObjectProvider<QdrantClient> qdrant) {
        this.parser = parser;
        this.store = store;
        this.feed = feed;
        this.properties = properties;
        this.status = status;
        this.embedding = embedding;
        this.qdrant = qdrant;
    }

    /**
     * @param referenceTime 평가 전용 기준 시각(ISO-8601, offset 필수) — eval-mode 일 때만, 아니면 null 이어야 한다
     * @throws InvalidRequestException    빈 질의 / 200자 초과 / referenceTime 형식·허용 위반 (→ 400). 메시지에 질의 내용 없음
     * @throws SearchUnavailableException 꺼짐·준비 안 됨·의존 장애 (→ 503)
     */
    public Result search(long ownerId, String query, String referenceTime) {
        long started = System.nanoTime();
        String q = validQuery(query);
        Instant reference = reference(referenceTime);
        requireReady();

        ParsedQuery parsed = reference == null ? parser.parse(q) : parser.parse(q, reference);
        Set<String> cameras = store.ownedCameras(ownerId);
        List<Item> items = cameras.isEmpty() ? List.of()   // 카메라가 없으면 Qdrant 를 부르지 않는다(빈 필터 금지)
                : parsed.filterOnly() ? filterOnly(ownerId, cameras, parsed) : semantic(ownerId, cameras, parsed);

        log.info("search: length={} dateRange={} hours={} semantic={} cameras={} results={} took={}ms",
                q.length(), parsed.hasDateRange(), parsed.hoursKst() != null, !parsed.filterOnly(), cameras.size(),
                items.size(), (System.nanoTime() - started) / 1_000_000);
        return new Result(parsed, items.isEmpty(), items);
    }

    private static String validQuery(String query) {
        if (query == null || query.isBlank()) {
            throw new InvalidRequestException("query is required");
        }
        if (query.codePointCount(0, query.length()) > MAX_QUERY_LENGTH) {
            throw new InvalidRequestException("query must be at most " + MAX_QUERY_LENGTH + " characters");
        }
        return query.strip();
    }

    /** referenceTime: 평가 모드에서만, offset 이 있는 ISO-8601 만(2절 18번). 운영 계약에 평가 전용 필드를 섞지 않기 위함. */
    private Instant reference(String referenceTime) {
        if (referenceTime == null) {
            return null;
        }
        if (!properties.evalMode()) {
            throw new InvalidRequestException("referenceTime is accepted only in evaluation mode");
        }
        try {
            return OffsetDateTime.parse(referenceTime).toInstant();
        } catch (DateTimeParseException e) {
            throw new InvalidRequestException("referenceTime must be ISO-8601 with a UTC offset (e.g. 2026-11-20T21:00:00+09:00)");
        }
    }

    private void requireReady() {
        RagStatus s = status.getIfAvailable();
        if (s == null) {
            throw new SearchUnavailableException(SearchUnavailableException.Kind.DISABLED, "search is disabled");
        }
        switch (s.state()) {
            case READY -> {
            }
            case DISABLED -> throw new SearchUnavailableException(SearchUnavailableException.Kind.DISABLED,
                    "search is disabled by the indexer (see server log)");
            case STARTING -> throw new SearchUnavailableException(SearchUnavailableException.Kind.UNAVAILABLE,
                    "search index is not ready");
        }
    }

    /** 의미 문장이 있는 질의: text 신호 → RRF → 접기 → 상위 N. */
    private List<Item> semantic(long ownerId, Set<String> cameras, ParsedQuery parsed) {
        SearchFilter filter = new SearchFilter(cameras,
                parsed.from() == null ? null : parsed.from().toEpochMilli(),
                parsed.to() == null ? null : parsed.to().toEpochMilli(),
                parsed.hoursKst(), null);
        List<List<ScoredPoint>> signals;
        try {
            float[] vector = embedding.getObject().embedQuery(parsed.text());   // 질의 경로 timeout(1.5 s)
            signals = qdrant.getObject().queryBatch(List.of(
                    new VectorQuery(QdrantClient.TEXT, vector, filter, CANDIDATES)));
        } catch (RagDependencyException e) {
            throw new SearchUnavailableException(SearchUnavailableException.Kind.UNAVAILABLE, e.getMessage());
        }
        List<Ranked> fused = fuse(List.of(QdrantClient.TEXT), signals);
        List<Ranked> top = fold(fused);
        return present(ownerId, top);
    }

    /** 의미 문장이 없는 질의(8.4): 필터에 맞는 이벤트를 접어서 최신순. 임계 없음. */
    private List<Item> filterOnly(long ownerId, Set<String> cameras, ParsedQuery parsed) {
        List<Ranked> newest = store.newest(cameras, parsed.from(), parsed.to(), parsed.hoursKst(), RESULT_LIMIT).stream()
                .map(f -> new Ranked(f.eventId(), f.episodeKey(), null, List.of()))
                .toList();
        return present(ownerId, newest);
    }

    /**
     * 서버 측 RRF(2절 8번): 신호마다 순위 r(1부터)에 1/(k + r) 을 더한다. 신호별 원래 cosine 은 임계 판정(8.3, 6-4)에 쓰려고
     * Qdrant 융합 대신 여기서 합친다. 같은 점수면 먼저 나온 신호의 순서를 유지한다.
     */
    static List<Ranked> fuse(List<String> names, List<List<ScoredPoint>> signals) {
        Map<String, double[]> score = new LinkedHashMap<>();
        Map<String, String> episode = new HashMap<>();
        Map<String, List<String>> matched = new HashMap<>();
        for (int s = 0; s < signals.size(); s++) {
            List<ScoredPoint> ranked = signals.get(s);
            for (int r = 0; r < ranked.size(); r++) {
                ScoredPoint p = ranked.get(r);
                score.computeIfAbsent(p.eventId(), k -> new double[1])[0] += 1.0 / (RRF_K + r + 1);
                episode.putIfAbsent(p.eventId(), p.episodeKey());
                matched.computeIfAbsent(p.eventId(), k -> new ArrayList<>()).add(names.get(s));
            }
        }
        List<Ranked> out = new ArrayList<>();
        score.forEach((id, sc) -> out.add(new Ranked(id, episode.get(id), sc[0], List.copyOf(matched.get(id)))));
        out.sort((a, b) -> Double.compare(b.score(), a.score()));   // 안정 정렬 — 동점은 처음 본 순서
        return out;
    }

    /** 같은 episode 는 최고 순위 하나만(5번 결정), 상위 N. */
    static List<Ranked> fold(List<Ranked> ranked) {
        Map<String, Ranked> best = new LinkedHashMap<>();
        for (Ranked r : ranked) {
            best.putIfAbsent(r.episodeKey(), r);
            if (best.size() == RESULT_LIMIT) {
                break;
            }
        }
        return List.copyOf(best.values());
    }

    /** 표시 정보는 피드와 같은 경로·모양(EventFeedService) — 순위 순서 유지, 그 사이 사라진 이벤트는 빠진다. */
    private List<Item> present(long ownerId, List<Ranked> ranked) {
        Map<String, Ranked> byId = new LinkedHashMap<>();
        ranked.forEach(r -> byId.put(r.eventId(), r));
        return feed.byIds(ownerId, List.copyOf(byId.keySet())).stream()
                .map(e -> {
                    Ranked r = byId.get(e.eventId());
                    return new Item(e, r.score(), r.matchedBy(), r.episodeKey());
                })
                .toList();
    }

    /** 융합·접기 중간 결과. */
    record Ranked(String eventId, String episodeKey, Double score, List<String> matchedBy) {
    }
}
