package com.spatialcam.server.search;

import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import lombok.extern.slf4j.Slf4j;

/**
 * 평가 모드(spatialcam.rag.eval-mode, RAG_EVAL_MODE)가 운영에 켜지지 않게 하는 기동 점검. 평가 모드는 /api/search 에 평가 전용 입력
 * (referenceTime·ablation)을 허용하고 응답에 debug(1위 cosine·물은 신호)를 싣는다 — 계정 격리는 그대로지만 운영 응답 모양과
 * 검색 동작을 바꿀 수 있는 손잡이라 운영에서는 꺼져 있어야 한다.
 *
 * <ul>
 *   <li>켜져 있으면 기동 시 WARN 1줄 — 로그만 봐도 평가 서버인지 알 수 있게.</li>
 *   <li>{@value #PROD_PROFILE} 프로필이 활성이면 기동을 거부한다(지금 레포에 그 프로필은 없다 — 운영 배포가 그 프로필을 쓰기
 *       시작하면 자동으로 막히게 미리 둔다). 배포 체크리스트의 "RAG_EVAL_MODE 없음" 이 첫 번째 방어선이다.</li>
 * </ul>
 */
@Slf4j
@Component
class EvalModeGuard {

    static final String PROD_PROFILE = "prod";

    EvalModeGuard(RagProperties properties, Environment environment) {
        check(properties.evalMode(), environment);
    }

    static void check(boolean evalMode, Environment environment) {
        if (!evalMode) {
            return;
        }
        if (environment.matchesProfiles(PROD_PROFILE)) {
            throw new IllegalStateException("spatialcam.rag.eval-mode=true is not allowed with the '" + PROD_PROFILE
                    + "' profile: unset RAG_EVAL_MODE on production servers");
        }
        log.warn("spatialcam.rag.eval-mode=true: /api/search accepts referenceTime and ablation and returns debug "
                + "— evaluation servers only, never production (RAG_EVAL_MODE)");
    }
}
