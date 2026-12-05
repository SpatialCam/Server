package com.spatialcam.server.metrics;

import io.micrometer.core.instrument.config.MeterFilter;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 지표 라벨 규칙: 바깥(Grafana Cloud)으로 나가는 지표에 사람·기기·이벤트를 가리키는 값이 실리지 않게 한다.
 *
 * <p>규칙 (회귀 시험: ManagementExposureTests):
 * <ol>
 *   <li>HTTP 요청 지표의 {@code uri} 는 경로 템플릿({@code /api/events/{eventId}})만. Spring MVC·RestClient 의 기본 동작이고,
 *       쿼리 문자열(검색어)은 라벨이 되지 않는다. 템플릿을 거치지 않은 경로가 섞여도 고유값이 {@value #MAX_URI_TAGS} 개를 넘으면
 *       그 뒤는 지표째 버린다 — 시리즈 폭증과 실제 경로(안의 id) 유출을 함께 막는 상한.</li>
 *   <li>아래 {@link #FORBIDDEN_TAGS} 는 어느 지표에 붙어도 내보내기 전에 떼어 낸다. 지표를 추가할 때 실수로 넣어도 나가지 않게 하는 보험.</li>
 *   <li>직접 만드는 지표의 태그는 코드에 박힌 고정 열거값만 쓴다(요청에서 온 문자열 금지) — 리뷰 항목.</li>
 * </ol>
 */
@Configuration(proxyBeanMethods = false)
public class MetricsConfig {

    /** uri 라벨 고유값 상한. 현재 템플릿 수(수십)보다 넉넉하고, 무료 수집 한도를 지킬 만큼 작다. */
    static final int MAX_URI_TAGS = 100;

    /** 고유값(카메라·이벤트·에피소드·사용자)이나 검색어가 될 수 있는 태그 이름. */
    static final String[] FORBIDDEN_TAGS = {
            "camera", "cameraId", "camera_id", "event", "eventId", "event_id", "episode", "episodeId", "episode_id",
            "user", "userId", "user_id", "username", "owner", "ownerId", "query", "q"};

    @Bean
    MeterFilter forbiddenTags() {
        return MeterFilter.ignoreTags(FORBIDDEN_TAGS);
    }

    @Bean
    MeterFilter serverUriLimit() {
        return MeterFilter.maximumAllowableTags("http.server.requests", "uri", MAX_URI_TAGS, MeterFilter.deny());
    }

    @Bean
    MeterFilter clientUriLimit() {
        return MeterFilter.maximumAllowableTags("http.client.requests", "uri", MAX_URI_TAGS, MeterFilter.deny());
    }
}
