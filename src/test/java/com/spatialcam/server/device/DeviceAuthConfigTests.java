package com.spatialcam.server.device;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.crypto.factory.PasswordEncoderFactories;

/**
 * 사용자 결정 E·F: 기기 인증은 기본 켜짐, 끄는 것은 gRPC 가 loopback 에만 bind 돼 있을 때만 — "인증 없음 ⇒ 밖에서 닿을 수
 * 없음" 을 설정 실수와 무관하게 기동 단계에서 보장한다.
 */
class DeviceAuthConfigTests {

    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties(DeviceAuthProperties.class)
    static class Beans {

        @Bean
        DeviceCredentialStore deviceCredentialStore() {
            return new DeviceAuthenticatorTests.FakeStore();
        }

        @Bean
        DeviceAuthenticator deviceAuthenticator(DeviceCredentialStore store, DeviceAuthProperties properties) {
            return new DeviceAuthenticator(store, PasswordEncoderFactories.createDelegatingPasswordEncoder(), properties);
        }
    }

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(Beans.class, DeviceAuthConfig.class);

    @Test
    void theInterceptorTrustsTheSameProxiesAsHttp() {
        // 3-인자 생성자(loopback 만)로 되돌리면 실패해야 한다 — 컨테이너 배포에서 게이트웨이를 믿지 못하게 되는 회귀
        String gateway = "127\\.\\d{1,3}\\.\\d{1,3}\\.\\d{1,3}|::1|172\\.30\\.0\\.1";
        runner.withPropertyValues("server.tomcat.remoteip.internal-proxies=" + gateway).run(ctx -> {
            assertThat(ctx).hasNotFailed();
            TrustedProxies trusted = ctx.getBean(DeviceAuthInterceptor.class).trustedProxies();
            assertThat(trusted.test(java.net.InetAddress.getByName("172.30.0.1"))).isTrue();
            assertThat(trusted.test(java.net.InetAddress.getByName("172.30.0.5"))).isFalse();
        });
        runner.withPropertyValues("server.tomcat.remoteip.internal-proxies=172\\.30\\.(")
                .run(ctx -> assertThat(ctx).hasFailed());
    }

    @Test
    void enabledByDefaultOnAnyAddress() {
        runner.withPropertyValues("spring.grpc.server.address=0.0.0.0").run(ctx -> {
            assertThat(ctx).hasNotFailed().hasSingleBean(DeviceAuthInterceptor.class);
            assertThat(ctx.getBean(DeviceAuthProperties.class).enabled()).isTrue();
        });
    }

    @ParameterizedTest
    @ValueSource(strings = {"127.0.0.1", "localhost", "::1"})
    void disablingIsAllowedOnLoopback(String address) {
        runner.withPropertyValues("spatialcam.grpc.device-auth.enabled=false", "spring.grpc.server.address=" + address)
                .run(ctx -> assertThat(ctx).hasNotFailed());
    }

    @ParameterizedTest
    @ValueSource(strings = {"0.0.0.0", "", "192.168.0.10", "no-such-host.invalid"})
    void disablingIsRefusedWhenReachableFromOtherHosts(String address) {
        runner.withPropertyValues("spatialcam.grpc.device-auth.enabled=false", "spring.grpc.server.address=" + address)
                .run(ctx -> assertThat(ctx).getFailure().rootCause()
                        .isInstanceOf(IllegalStateException.class)
                        .hasMessageContaining("spatialcam.grpc.device-auth.enabled=false")
                        .hasMessageContaining("loopback"));
    }

    @Test
    void disablingIsRefusedWhenNoAddressIsSet() {
        runner.withPropertyValues("spatialcam.grpc.device-auth.enabled=false")      // 주소 없음 = 전체 인터페이스
                .run(ctx -> assertThat(ctx).hasFailed());
    }

    /** gRPC 를 서블릿(8080)으로도 내면 bind 주소 검사 밖이다 — 인증 끔과 함께 쓸 수 없다. */
    @Test
    void disablingIsRefusedTogetherWithGrpcOverServlet() {
        runner.withPropertyValues("spatialcam.grpc.device-auth.enabled=false", "spring.grpc.server.address=127.0.0.1",
                        "spring.grpc.server.servlet.enabled=true")
                .run(ctx -> assertThat(ctx).getFailure().rootCause()
                        .isInstanceOf(IllegalStateException.class)
                        .hasMessageContaining("spring.grpc.server.servlet.enabled=true"));
    }

    /** 기동 후 확인(GrpcServerStartedEvent): 실제 TCP listen socket 이 하나라도 loopback 이 아니면 기동 실패. */
    @Test
    void listenSocketsMustAllBeLoopbackWhenDisabled() {
        DeviceAuthConfig.requireLoopback(List.of(new InetSocketAddress("127.0.0.1", 50051),
                new InetSocketAddress("::1", 50051), new SocketAddress() { }));   // TCP 가 아닌 주소(in-process 등)는 통과

        for (InetSocketAddress open : List.of(new InetSocketAddress("0.0.0.0", 50051),
                new InetSocketAddress("192.168.0.10", 50051), new InetSocketAddress(50051))) {
            assertThatThrownBy(() -> DeviceAuthConfig.requireLoopback(List.of(new InetSocketAddress("127.0.0.1", 1), open)))
                    .as(open.toString())
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("reachable from other hosts");
        }
    }
}
