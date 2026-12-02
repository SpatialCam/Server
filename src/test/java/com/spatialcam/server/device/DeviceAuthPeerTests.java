package com.spatialcam.server.device;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.regex.Pattern;

import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

import io.grpc.Attributes;
import io.grpc.Grpc;
import io.grpc.Metadata;
import io.grpc.ServerCall;

/**
 * 기기 인증 실패 로그의 peer 주소: x-real-ip 는 HTTP 의 X-Forwarded-For 와 같은 신뢰 범위(TRUSTED_PROXIES)에서 온 연결일 때만 쓴다.
 * 컨테이너 배포에서 nginx 의 연결은 app-net 게이트웨이(172.30.0.1)로 들어온다.
 */
class DeviceAuthPeerTests {

    /** compose.prod.yaml 의 TRUSTED_PROXIES 와 같은 값. */
    private static final String PROD_TRUSTED =
            "127\\.\\d{1,3}\\.\\d{1,3}\\.\\d{1,3}|0:0:0:0:0:0:0:1|::1|172\\.30\\.0\\.1";

    @SuppressWarnings("unchecked")
    private static ServerCall<?, ?> callFrom(String address) throws Exception {
        ServerCall<Object, Object> call = mock(ServerCall.class);
        when(call.getAttributes()).thenReturn(Attributes.newBuilder()
                .set(Grpc.TRANSPORT_ATTR_REMOTE_ADDR, new InetSocketAddress(InetAddress.getByName(address), 40000))
                .build());
        return call;
    }

    private static Metadata realIp(String value) {
        Metadata headers = new Metadata();
        headers.put(DeviceAuthInterceptor.REAL_IP, value);
        return headers;
    }

    private static Pattern prod() {
        return DeviceAuthConfig.trustedProxies(
                new MockEnvironment().withProperty(DeviceAuthConfig.TRUSTED_PROXIES_PROPERTY, PROD_TRUSTED));
    }

    @Test
    void theAppNetGatewayIsTrustedWhenTrustedProxiesSaysSo() throws Exception {
        assertThat(DeviceAuthInterceptor.peer(callFrom("172.30.0.1"), realIp("203.0.113.7"), prod()))
                .isEqualTo("203.0.113.7");
        // loopback(호스트 nginx → 호스트 앱)도 그대로
        assertThat(DeviceAuthInterceptor.peer(callFrom("127.0.0.1"), realIp("203.0.113.8"), prod()))
                .isEqualTo("203.0.113.8");
    }

    @Test
    void otherPeersCannotChooseTheirLoggedAddress() throws Exception {
        // 같은 app-net 의 다른 컨테이너·게이트웨이가 아닌 주소가 보낸 x-real-ip 는 위조일 수 있다
        assertThat(DeviceAuthInterceptor.peer(callFrom("172.30.0.5"), realIp("1.2.3.4"), prod())).isEqualTo("172.30.0.5");
        assertThat(DeviceAuthInterceptor.peer(callFrom("198.51.100.9"), realIp("1.2.3.4"), prod())).isEqualTo("198.51.100.9");
        // 전체 일치 — 접두사로 끼어들지 않는다
        assertThat(DeviceAuthInterceptor.peer(callFrom("172.30.0.10"), realIp("1.2.3.4"), prod())).isEqualTo("172.30.0.10");
        // 믿는 프록시라도 주소 모양이 아니면 버린다
        assertThat(DeviceAuthInterceptor.peer(callFrom("172.30.0.1"), realIp("1.2.3.4 forged=yes"), prod()))
                .isEqualTo("172.30.0.1");
    }

    @Test
    void withoutTrustedProxiesOnlyLoopbackIsTrusted() throws Exception {
        Pattern fallback = DeviceAuthConfig.trustedProxies(new MockEnvironment());
        assertThat(fallback).isSameAs(DeviceAuthInterceptor.LOOPBACK_ONLY);
        assertThat(DeviceAuthInterceptor.peer(callFrom("172.30.0.1"), realIp("203.0.113.7"), fallback)).isEqualTo("172.30.0.1");
        assertThat(DeviceAuthInterceptor.peer(callFrom("::1"), realIp("203.0.113.7"), fallback)).isEqualTo("203.0.113.7");
    }

    @Test
    void anInvalidPatternFailsStartup() {
        assertThatThrownBy(() -> DeviceAuthConfig.trustedProxies(
                new MockEnvironment().withProperty(DeviceAuthConfig.TRUSTED_PROXIES_PROPERTY, "172\\.30\\.(")))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("TRUSTED_PROXIES");
    }
}
