package com.spatialcam.server.search;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.mock.env.MockEnvironment;

/** 평가 모드 기동 점검: 꺼져 있으면 조용히, 켜져 있으면 WARN, prod 프로필에서는 기동 거부. */
@ExtendWith(OutputCaptureExtension.class)
class EvalModeGuardTests {

    @Test
    void offIsSilent(CapturedOutput output) {
        MockEnvironment prod = new MockEnvironment();
        prod.setActiveProfiles(EvalModeGuard.PROD_PROFILE);

        EvalModeGuard.check(false, prod);

        assertThat(output).doesNotContain("eval-mode");
    }

    @Test
    void onWarnsOnce(CapturedOutput output) {
        EvalModeGuard.check(true, new MockEnvironment());

        assertThat(output).contains("WARN").contains("spatialcam.rag.eval-mode=true");
    }

    @Test
    void onIsRefusedWithTheProdProfile() {
        MockEnvironment env = new MockEnvironment();
        env.setActiveProfiles("rag", EvalModeGuard.PROD_PROFILE);

        assertThatThrownBy(() -> EvalModeGuard.check(true, env))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("RAG_EVAL_MODE");
    }
}
