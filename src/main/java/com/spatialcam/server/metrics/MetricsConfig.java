package com.spatialcam.server.metrics;

import java.util.Set;

import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.Tag;
import io.micrometer.core.instrument.config.MeterFilter;
import io.micrometer.core.instrument.config.MeterFilterReply;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 지표 라벨 규칙: 바깥(Grafana Cloud)으로 나가는 지표에 사람·기기·이벤트를 가리키는 값이 실리지 않게 한다.
 *
 * <p>규칙 (회귀 시험: ManagementExposureTests·MetricsConfigTests):
 * <ol>
 *   <li>HTTP 요청 지표의 {@code uri} 는 경로 템플릿({@code /api/events/{eventId}})이다. Spring MVC·RestClient 의 기본 동작이고,
 *       매핑이 없는 경로는 {@code NOT_FOUND}·{@code UNKNOWN} 으로 접힌다 — 실제 경로(안의 id)가 라벨이 되지 않는 1차 방어는 이것이다.
 *       쿼리 문자열(검색어)은 라벨이 되지 않는다. 고유값 상한 {@value #MAX_URI_TAGS} 는 템플릿을 거치지 않은 경로가 생겼을 때
 *       시리즈 폭증을 막는 보험일 뿐이다(그 전의 100개는 나간다).</li>
 *   <li>{@link #FORBIDDEN_TAGS} 는 어느 지표에 붙어도 내보내기 전에 떼어 낸다(이름이 정확히 같을 때). 내장 지표가 쓰는 name·id·uri·path
 *       는 넣지 않는다.</li>
 *   <li>이 서버가 만드는 {@code spatialcam.*} 지표는 <b>허용 목록</b>: 태그 키가 {@link #APP_TAG_KEYS} 밖이면 지표째 버린다. 값은
 *       {@link AppMetrics} 가 enum 상수로만 받는다(요청에서 온 문자열 금지). 주의: 금지 이름 태그는 이 판정 전에(map 단계) 떼어지므로,
 *       금지 이름만 덧붙은 지표는 버려지지 않고 그 태그 없이 통과한다(값은 나가지 않지만 다른 값끼리 합산된다).</li>
 * </ol>
 */
@Configuration(proxyBeanMethods = false)
public class MetricsConfig {

    /** uri 라벨 고유값 상한. 현재 템플릿 수(수십)보다 넉넉하고, 무료 수집 한도를 지킬 만큼 작다. */
    static final int MAX_URI_TAGS = 100;

    /** 고유값(카메라·이벤트·에피소드·사용자·기기·프로필·오브젝트)이나 원문(검색어·문장)이 될 수 있는 태그 이름. */
    static final String[] FORBIDDEN_TAGS = {
            "camera", "cameraId", "camera_id", "event", "eventId", "event_id", "episode", "episodeId", "episode_id",
            "user", "userId", "user_id", "username", "owner", "ownerId", "owner_id", "account", "accountId", "email",
            "device", "deviceId", "device_id", "serial", "profile", "profileId", "profile_id", "person", "personId",
            "unknown", "unknownId", "track", "trackId", "track_id", "clip", "clipId", "segment", "run", "runId", "run_id",
            "key", "objectKey", "bucket", "token", "ip", "clientIp", "remoteAddr", "peer", "net.peer.name", "net.sock.peer.addr",
            "query", "q", "text", "prompt", "search"};

    /** {@code spatialcam.*} 지표에 허용하는 태그 키(공통 태그 application 포함). */
    static final Set<String> APP_TAG_KEYS = Set.of("application", "kind", "result", "outcome", "stage", "source", "reason");

    static final String APP_PREFIX = "spatialcam.";

    @Bean
    MeterFilter appTagAllowlist() {
        return new MeterFilter() {
            @Override
            public MeterFilterReply accept(Meter.Id id) {
                if (!id.getName().startsWith(APP_PREFIX)) {
                    return MeterFilterReply.NEUTRAL;
                }
                for (Tag tag : id.getTagsAsIterable()) {
                    if (!APP_TAG_KEYS.contains(tag.getKey())) {
                        return MeterFilterReply.DENY;
                    }
                }
                return MeterFilterReply.NEUTRAL;
            }
        };
    }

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
