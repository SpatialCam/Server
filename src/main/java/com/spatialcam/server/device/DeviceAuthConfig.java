package com.spatialcam.server.device;

import java.net.InetAddress;
import java.net.UnknownHostException;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.grpc.server.GlobalServerInterceptor;

/**
 * 기기 인증 interceptor 등록 + 개발용 끔의 안전장치 (사용자 결정 E·F).
 *
 * <p>{@link GlobalServerInterceptor} 로 모든 gRPC 서비스에 건다. 인증을 끄면({@code spatialcam.grpc.device-auth.enabled=false})
 * gRPC 가 loopback 에만 bind 돼 있을 때만 기동한다 — "인증 없음 ⇒ 밖에서 닿을 수 없음" 을 설정 실수와 무관하게 보장한다.
 * bind 주소는 {@code spring.grpc.server.address}(비면 전체 인터페이스 = 거부), 기본값은 application.properties 의 127.0.0.1.
 * 끈 채로 뜨면 기동 때마다 WARN.
 */
@Configuration(proxyBeanMethods = false)
public class DeviceAuthConfig {

    static final String ADDRESS_PROPERTY = "spring.grpc.server.address";

    private static final Logger log = LoggerFactory.getLogger(DeviceAuthConfig.class);

    @Bean
    @GlobalServerInterceptor
    DeviceAuthInterceptor deviceAuthInterceptor(DeviceAuthenticator authenticator, DeviceCredentialStore store,
                                                DeviceAuthProperties properties, Environment environment) {
        if (!properties.enabled()) {
            String address = environment.getProperty(ADDRESS_PROPERTY, "");
            if (!isLoopback(address)) {
                throw new IllegalStateException("spatialcam.grpc.device-auth.enabled=false is only allowed when "
                        + ADDRESS_PROPERTY + " is a loopback address (got '" + address + "'): an unauthenticated gRPC"
                        + " port must not be reachable from other hosts");
            }
            log.warn("EDGE DEVICE AUTHENTICATION IS DISABLED (development only) — gRPC accepts any camera_id on {}",
                    address);
        }
        return new DeviceAuthInterceptor(authenticator, new LastSeenRecorder(store, properties.lastSeenInterval()),
                properties.enabled());
    }

    /** 리터럴 주소·localhost 만 판단한다. 비었으면 전체 인터페이스라 false. 해석할 수 없는 이름도 false(안전한 쪽). */
    static boolean isLoopback(String address) {
        if (address == null || address.isBlank()) {
            return false;
        }
        try {
            return InetAddress.getByName(address.trim()).isLoopbackAddress();
        } catch (UnknownHostException e) {
            return false;
        }
    }
}
