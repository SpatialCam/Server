package com.spatialcam.server.metrics;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;

import com.spatialcam.server.ServerApplication;

/** actuator 가 앱 포트에 합쳐지는 설정으로는 뜨지 않는다(ManagementPortGuard). */
class ManagementPortGuardTests {

    @Test
    void emptyOrMissingManagementPortIsRefused() {
        for (String empty : new String[] {null, "", " "}) {
            assertThatThrownBy(() -> ManagementPortGuard.check(empty, "8080")).as("'%s'", empty)
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("must be set");
        }
    }

    @Test
    void theAppPortIsRefused() {
        assertThatThrownBy(() -> ManagementPortGuard.check("8080", "8080")).hasMessageContaining("must differ");
        assertThatThrownBy(() -> ManagementPortGuard.check("8080", null)).hasMessageContaining("must differ");   // Boot 기본 8080
        assertThatThrownBy(() -> ManagementPortGuard.check("9000", " 9000 ")).hasMessageContaining("must differ");
        assertThatThrownBy(() -> ManagementPortGuard.check("80a1", "8080")).hasMessageContaining("not a port number");
    }

    @Test
    void aSeparatePortDisabledOrRandomPortsAreAllowed() {
        assertThatCode(() -> ManagementPortGuard.check("8081", "8080")).doesNotThrowAnyException();
        assertThatCode(() -> ManagementPortGuard.check("-1", "8080")).doesNotThrowAnyException();   // management 끔
        assertThatCode(() -> ManagementPortGuard.check("0", "0")).doesNotThrowAnyException();       // 시험의 무작위 포트(서로 다름)
        assertThatCode(() -> ManagementPortGuard.check("-1", "-1")).doesNotThrowAnyException();
    }

    /**
     * 실제 기동 경로(spring.factories 등록·application.properties 의 ${MANAGEMENT_PORT:8081}): .env 에 {@code MANAGEMENT_PORT=} 처럼 빈 값이면
     * 컨텍스트를 만들기 전에 멈춘다(DB·웹 서버에 닿지 않는다). 같은 값({@code MANAGEMENT_PORT=8080})도 같다.
     * 값은 명령줄 인자(가장 높은 우선순위)로 준다 — 셸에 MANAGEMENT_PORT·HTTP_PORT 가 export 돼 있어도 시험이 흔들리지 않게.
     */
    @Test
    void theApplicationDoesNotStartWithAnEmptyOrSharedManagementPort() {
        for (String[] args : java.util.List.of(new String[] {"--MANAGEMENT_PORT="}, new String[] {"--MANAGEMENT_PORT=8080", "--HTTP_PORT=8080"},
                new String[] {"--MANAGEMENT_PORT=18080", "--HTTP_PORT=18080"})) {
            SpringApplication app = new SpringApplication(ServerApplication.class);
            app.setWebApplicationType(WebApplicationType.NONE);
            assertThatThrownBy(() -> app.run(args)).as("%s", java.util.Arrays.toString(args)).isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("actuator would share the public app port");
        }
    }
}
