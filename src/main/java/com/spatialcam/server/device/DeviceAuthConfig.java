package com.spatialcam.server.device;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.net.UnknownHostException;
import java.util.List;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationListener;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.grpc.server.GlobalServerInterceptor;
import org.springframework.grpc.server.lifecycle.GrpcServerStartedEvent;

/**
 * 기기 인증 interceptor 등록 + 개발용 끔의 안전장치 (사용자 결정 E·F).
 *
 * <p>{@link GlobalServerInterceptor} 로 모든 gRPC 서비스에 건다. 인증을 끄면({@code spatialcam.grpc.device-auth.enabled=false})
 * "인증 없음 ⇒ 밖에서 닿을 수 없음" 을 설정 실수와 무관하게 두 번 확인한다:
 * <ol>
 *   <li>기동 전: {@code spring.grpc.server.address} 가 loopback 이어야 한다(비면 전체 인터페이스 = 거부). gRPC 를 서블릿(8080)
 *       으로도 내는 {@code spring.grpc.server.servlet.enabled=true} 와는 함께 쓸 수 없다 — 그 경로는 이 주소 검사 밖이다.</li>
 *   <li>기동 후: gRPC 서버가 실제로 연 TCP listen socket 이 전부 loopback 인지({@link GrpcServerStartedEvent}). 아니면 기동을
 *       실패시킨다 — 설정 키의 해석이 바뀌거나 다른 경로로 주소가 정해져도 결과를 본다.</li>
 * </ol>
 * 끈 채로 뜨면 기동 때마다 WARN. 기본값(application.properties): 인증 켜짐, bind 127.0.0.1.
 */
@Configuration(proxyBeanMethods = false)
public class DeviceAuthConfig {

    static final String ADDRESS_PROPERTY = "spring.grpc.server.address";
    static final String SERVLET_PROPERTY = "spring.grpc.server.servlet.enabled";
    static final String DISABLED = "spatialcam.grpc.device-auth.enabled=false";
    /** HTTP 의 X-Forwarded-For 신뢰 범위(TRUSTED_PROXIES). gRPC 의 x-real-ip 도 같은 범위로 판정한다. */
    static final String TRUSTED_PROXIES_PROPERTY = "server.tomcat.remoteip.internal-proxies";

    private static final Logger log = LoggerFactory.getLogger(DeviceAuthConfig.class);

    @Bean
    @GlobalServerInterceptor
    DeviceAuthInterceptor deviceAuthInterceptor(DeviceAuthenticator authenticator, DeviceCredentialStore store,
                                                DeviceAuthProperties properties, Environment environment) {
        if (!properties.enabled()) {
            String address = environment.getProperty(ADDRESS_PROPERTY, "");
            if (!isLoopback(address)) {
                throw new IllegalStateException(DISABLED + " is only allowed when " + ADDRESS_PROPERTY
                        + " is a loopback address (got '" + address + "'): an unauthenticated gRPC port must not be"
                        + " reachable from other hosts");
            }
            if ("true".equalsIgnoreCase(environment.getProperty(SERVLET_PROPERTY, "").trim())) {
                throw new IllegalStateException(DISABLED + " cannot be combined with " + SERVLET_PROPERTY
                        + "=true: gRPC over the servlet port is outside the loopback address check");
            }
            log.warn("EDGE DEVICE AUTHENTICATION IS DISABLED (development only) — gRPC accepts any camera_id on {}",
                    address);
        }
        return new DeviceAuthInterceptor(authenticator, new LastSeenRecorder(store, properties.lastSeenInterval()),
                properties.enabled(), trustedProxies(environment));
    }

    /**
     * x-real-ip 를 믿을 peer 패턴 = HTTP 와 같은 {@value #TRUSTED_PROXIES_PROPERTY}. 비었거나 없으면 loopback 만. 정규식이
     * 틀리면 기동 실패(Tomcat 도 같은 값으로 실패한다 — 한쪽만 다르게 해석되지 않게).
     */
    static Pattern trustedProxies(Environment environment) {
        String value = environment.getProperty(TRUSTED_PROXIES_PROPERTY, "").trim();
        if (value.isEmpty()) {
            return DeviceAuthInterceptor.LOOPBACK_ONLY;
        }
        try {
            return Pattern.compile(value);
        } catch (PatternSyntaxException e) {
            throw new IllegalStateException(TRUSTED_PROXIES_PROPERTY + " (TRUSTED_PROXIES) is not a valid regular expression",
                    e);
        }
    }

    /** 기동 후 확인: 인증이 꺼져 있으면 실제 listen socket 이 전부 loopback 이어야 한다. 켜져 있으면 아무것도 하지 않는다. */
    @Bean
    ApplicationListener<GrpcServerStartedEvent> deviceAuthDisabledListenGuard(DeviceAuthProperties properties) {
        return event -> {
            if (!properties.enabled()) {
                requireLoopback(event.getServer().getListenSockets());
                log.warn("gRPC is listening without device authentication on {} (loopback only)",
                        event.getServer().getListenSockets());
            }
        };
    }

    /**
     * TCP socket 은 loopback 이어야 한다. TCP 가 아닌 주소(in-process, unix domain socket)는 다른 호스트에서 닿을 수 없으므로
     * 통과.
     *
     * @throws IllegalStateException loopback 이 아닌 TCP socket 이 있음 — 기동이 실패한다
     */
    static void requireLoopback(List<? extends SocketAddress> sockets) {
        for (SocketAddress socket : sockets) {
            if (socket instanceof InetSocketAddress inet
                    && (inet.getAddress() == null || !inet.getAddress().isLoopbackAddress())) {
                throw new IllegalStateException(DISABLED + " but gRPC is listening on " + socket
                        + " which is reachable from other hosts — refusing to run");
            }
        }
    }

    /**
     * 비었으면 전체 인터페이스라 false. 리터럴 주소는 그대로 판단하고, 이름(localhost 등)은 {@link InetAddress#getByName}
     * 으로 <b>해석(DNS·hosts 조회)</b>한 결과로 판단한다. 해석할 수 없는 이름은 false(안전한 쪽). 실제 bind 결과는 기동 후
     * {@link #requireLoopback} 이 다시 본다.
     */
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
