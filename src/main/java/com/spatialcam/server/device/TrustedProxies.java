package com.spatialcam.server.device;

import java.net.InetAddress;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

import org.apache.catalina.util.NetMaskSet;

/**
 * x-real-ip(gRPC)를 믿을 peer 판정 — HTTP 의 RemoteIpValve(X-Forwarded-For)와 <b>같은 값을 같은 규칙으로</b> 읽는다
 * (Tomcat 11 {@code RemoteIpValve.setInternalProxies}):
 * <ul>
 *   <li>null·빈 값 → 아무도 믿지 않는다.</li>
 *   <li>{@code /} 가 들어가면(첫 글자 제외) CIDR 목록 → Tomcat 의 {@link NetMaskSet} 그대로(Boot 4.1 기본값이 이 형식).</li>
 *   <li>그 밖에는 정규식 — 주소 문자열({@link InetAddress#getHostAddress()}) 전체 일치.</li>
 * </ul>
 * 해석할 수 없는 값은 기동 실패(Tomcat 도 같은 값으로 실패한다). 원문은 cause 메시지에 남을 수 있다 — 프록시 주소라 비밀값이 아니다.
 *
 * <p>읽는 키는 {@code server.tomcat.remoteip.internal-proxies} 하나다. Tomcat 의 {@code trusted-proxies}(X-Forwarded-For 사슬
 * 중간의 추가 프록시)는 이 앱이 쓰지 않으므로 보지 않는다 — 그 키를 쓰게 되면 gRPC 판정에도 같이 넣어야 한다.
 */
final class TrustedProxies implements Predicate<InetAddress> {

    /** loopback 만 — 3-인자 생성자(시험·단독 실행)의 기본. */
    static final TrustedProxies LOOPBACK_ONLY = new TrustedProxies("loopback", InetAddress::isLoopbackAddress);
    static final TrustedProxies NONE = new TrustedProxies("none", a -> false);

    private final String description;
    private final Predicate<InetAddress> test;

    private TrustedProxies(String description, Predicate<InetAddress> test) {
        this.description = description;
        this.test = test;
    }

    static TrustedProxies of(String value) {
        if (value == null || value.isEmpty()) {
            return NONE;
        }
        if (value.indexOf('/') > 0) {
            NetMaskSet cidr;
            try {
                cidr = NetMaskSet.parse(value);
            } catch (IllegalArgumentException e) {
                throw new IllegalStateException(DeviceAuthConfig.TRUSTED_PROXIES_PROPERTY
                        + " (TRUSTED_PROXIES) is not a valid CIDR list", e);
            }
            return new TrustedProxies("cidr " + value, cidr::contains);
        }
        Pattern regex;
        try {
            regex = Pattern.compile(value);
        } catch (PatternSyntaxException e) {
            throw new IllegalStateException(DeviceAuthConfig.TRUSTED_PROXIES_PROPERTY
                    + " (TRUSTED_PROXIES) is not a valid regular expression", e);
        }
        return new TrustedProxies("regex " + value, a -> regex.matcher(a.getHostAddress()).matches());
    }

    @Override
    public boolean test(InetAddress address) {
        return test.test(address);
    }

    @Override
    public String toString() {
        return description;
    }
}
