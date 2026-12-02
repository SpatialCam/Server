package com.spatialcam.server.device;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.net.InetAddress;
import java.net.InetSocketAddress;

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

    private static TrustedProxies prod() {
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
        // IPv4-mapped IPv6 로 와도 같은 주소로 판정(InetAddress 가 Inet4Address 로 바꾼다)
        assertThat(DeviceAuthInterceptor.peer(callFrom("::ffff:172.30.0.1"), realIp("203.0.113.9"), prod()))
                .isEqualTo("203.0.113.9");
        assertThat(DeviceAuthInterceptor.peer(callFrom("::ffff:172.30.0.5"), realIp("1.2.3.4"), prod())).isEqualTo("172.30.0.5");
        // 전체 일치 — 접두사로 끼어들지 않는다
        assertThat(DeviceAuthInterceptor.peer(callFrom("172.30.0.10"), realIp("1.2.3.4"), prod())).isEqualTo("172.30.0.10");
        // 믿는 프록시라도 주소 모양이 아니면 버린다
        assertThat(DeviceAuthInterceptor.peer(callFrom("172.30.0.1"), realIp("1.2.3.4 forged=yes"), prod()))
                .isEqualTo("172.30.0.1");
    }

    @Test
    void anEmptyValueTrustsNobodyLikeTomcat() throws Exception {
        // TRUSTED_PROXIES= (빈 값) → RemoteIpValve.setInternalProxies("") = 아무도 믿지 않음. gRPC 도 같게
        TrustedProxies none = DeviceAuthConfig.trustedProxies(
                new MockEnvironment().withProperty(DeviceAuthConfig.TRUSTED_PROXIES_PROPERTY, ""));
        assertThat(DeviceAuthInterceptor.peer(callFrom("127.0.0.1"), realIp("203.0.113.7"), none)).isEqualTo("127.0.0.1");
        assertThat(DeviceAuthInterceptor.peer(callFrom("172.30.0.1"), realIp("203.0.113.7"), none)).isEqualTo("172.30.0.1");
    }

    @Test
    void aMissingKeyUsesBootsDefaultCidrListLikeTomcat() throws Exception {
        // 키 자체가 없으면 Boot 기본값(사설·loopback CIDR) — Tomcat 과 같은 값·같은 해석
        TrustedProxies defaults = DeviceAuthConfig.trustedProxies(new MockEnvironment());
        assertThat(defaults.toString()).startsWith("cidr ");
        assertThat(defaults.test(InetAddress.getByName("127.0.0.1"))).isTrue();
        assertThat(defaults.test(InetAddress.getByName("172.30.0.5"))).isTrue();     // 172.16.0.0/12
        assertThat(defaults.test(InetAddress.getByName("::1"))).isTrue();
        assertThat(defaults.test(InetAddress.getByName("203.0.113.7"))).isFalse();
    }

    @Test
    void aCidrListIsReadLikeTomcat() throws Exception {
        TrustedProxies cidr = DeviceAuthConfig.trustedProxies(
                new MockEnvironment().withProperty(DeviceAuthConfig.TRUSTED_PROXIES_PROPERTY, "127.0.0.0/8, 172.30.0.1/32"));
        assertThat(DeviceAuthInterceptor.peer(callFrom("172.30.0.1"), realIp("203.0.113.7"), cidr)).isEqualTo("203.0.113.7");
        assertThat(DeviceAuthInterceptor.peer(callFrom("172.30.0.5"), realIp("203.0.113.7"), cidr)).isEqualTo("172.30.0.5");
    }

    @Test
    void anUnreadableValueFailsStartup() {
        assertThatThrownBy(() -> DeviceAuthConfig.trustedProxies(
                new MockEnvironment().withProperty(DeviceAuthConfig.TRUSTED_PROXIES_PROPERTY, "172\\.30\\.(")))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("regular expression");
        assertThatThrownBy(() -> DeviceAuthConfig.trustedProxies(
                new MockEnvironment().withProperty(DeviceAuthConfig.TRUSTED_PROXIES_PROPERTY, "10.0.0.0/99")))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("CIDR");
    }
}
