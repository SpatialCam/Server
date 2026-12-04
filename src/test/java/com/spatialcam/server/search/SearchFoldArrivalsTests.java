package com.spatialcam.server.search;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.spatialcam.server.search.SearchService.Ranked;

/** 검색의 같은 도착 접기(12-04): 접힌 SETTLED 와 그 체류가 둘 다 결과에 있을 때만 체류 카드 하나로. */
class SearchFoldArrivalsTests {

    @Test
    void settledAndItsStayBecomeOneCardAtTheBetterPosition() {
        List<Ranked> ranked = List.of(
                new Ranked("settled", "settled", 0.03, List.of("text")),
                new Ranked("fall", "fall", 0.02, List.of("text")),
                new Ranked("started", "ep-1", 0.01, List.of("frame")));

        List<Ranked> folded = SearchService.foldArrivals(ranked, Map.of("settled", "ep-1"));

        assertThat(folded).containsExactly(
                new Ranked("started", "ep-1", 0.03, List.of("text", "frame")),
                new Ranked("fall", "fall", 0.02, List.of("text")));
    }

    @Test
    void settledStaysWhenItsStayIsNotInTheResults() {
        List<Ranked> ranked = List.of(new Ranked("settled", "settled", null, List.of()),
                new Ranked("fall", "fall", null, List.of()));

        assertThat(SearchService.foldArrivals(ranked, Map.of("settled", "ep-9"))).isEqualTo(ranked);
        assertThat(SearchService.foldArrivals(ranked, Map.of())).isSameAs(ranked);
    }

    /** 필터 질의(점수 없음): 체류 대표가 ENDED 여도 같은 episode 면 접힌다 — 자리는 앞선 쪽. */
    @Test
    void filterResultsFoldByEpisodeWithoutScores() {
        List<Ranked> ranked = List.of(new Ranked("ended", "ep-1", null, List.of()),
                new Ranked("other", "other", null, List.of()),
                new Ranked("settled", "settled", null, List.of()));

        assertThat(SearchService.foldArrivals(ranked, Map.of("settled", "ep-1"))).containsExactly(
                new Ranked("ended", "ep-1", null, List.of()), new Ranked("other", "other", null, List.of()));
    }
}
