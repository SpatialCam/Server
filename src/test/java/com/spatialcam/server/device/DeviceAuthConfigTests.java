package com.spatialcam.server.device;

import static org.assertj.core.api.Assertions.assertThat;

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
}
