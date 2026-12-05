package com.spatialcam.server.metrics;

import org.springframework.boot.EnvironmentPostProcessor;
import org.springframework.boot.SpringApplication;
import org.springframework.core.env.ConfigurableEnvironment;

/**
 * 기동 가드: actuator 가 앱 포트(8080 — nginx 가 인터넷에 넘기는 포트)에 합쳐진 채로는 뜨지 않는다.
 *
 * <p>앱 보안 체인의 마지막 규칙이 permitAll 이라, management 포트가 비거나(.env 의 {@code MANAGEMENT_PORT=}) 앱 포트와 같으면
 * /actuator/health·/actuator/prometheus 가 앱 포트에서 인증 없이 열린다. Boot 도 지금 설정(management 주소를 따로 둠)에서는
 * 그 조합을 거부하지만(측정: "Management-specific server address cannot be configured…"), 그것은 주소 설정에 기댄 우연이다 —
 * 이 가드는 포트만으로 판단해 같은 결론을 명시적으로 고정한다. 바깥쪽 2차 방어는 nginx {@code location ^~ /actuator { return 404; }}.
 *
 * <p>규칙: management 포트가 없음(빈 값 포함) → 거부. 앱 포트와 같은 양수 → 거부. {@code -1}(management 끔) 허용.
 * 둘 다 {@code 0}(시험의 무작위 포트 — 서로 다른 포트가 된다) 허용.
 *
 * <p>한계: server.port 와만 비교한다. HTTP_PORT·MANAGEMENT_PORT 를 서로 바꿔 넣는 실수(앱이 8081, actuator 가 8080)는 잡지 못한다 —
 * 그때 바깥 방어는 nginx 의 /actuator 404 다. management 주소(MANAGEMENT_ADDRESS)도 검사하지 않는다(0.0.0.0 금지는 compose 와 리뷰가 지킨다).
 *
 * <p>컨텍스트를 만들기 전(EnvironmentPostProcessor)에 본다 — 웹 서버가 한 번이라도 열리기 전에 멈춘다.
 * 등록: META-INF/spring.factories.
 */
public class ManagementPortGuard implements EnvironmentPostProcessor {

    static final int DEFAULT_SERVER_PORT = 8080;

    @Override
    public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
        check(environment.getProperty("management.server.port"), environment.getProperty("server.port"));
    }

    /**
     * @param management management.server.port 원문(없으면 null, 빈 문자열 가능)
     * @param server     server.port 원문(없으면 Boot 기본 8080)
     * @throws IllegalStateException actuator 가 앱 포트에 합쳐지는 설정
     */
    static void check(String management, String server) {
        if (management == null || management.isBlank()) {
            throw new IllegalStateException("management.server.port must be set (MANAGEMENT_PORT is empty): actuator would "
                    + "share the public app port. Use a separate port, or -1 to disable it");
        }
        int mgmt = parse("management.server.port", management);
        int app = server == null || server.isBlank() ? DEFAULT_SERVER_PORT : parse("server.port", server);
        if (mgmt > 0 && mgmt == app) {
            throw new IllegalStateException("management.server.port must differ from server.port (" + app
                    + "): actuator would share the public app port. Use a separate port, or -1 to disable it");
        }
    }

    private static int parse(String name, String value) {
        try {
            return Integer.parseInt(value.trim());
        } catch (NumberFormatException e) {
            throw new IllegalStateException(name + " is not a port number: '" + value + "'", e);
        }
    }
}
