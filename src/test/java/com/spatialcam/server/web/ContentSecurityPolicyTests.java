package com.spatialcam.server.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.URI;

import org.junit.jupiter.api.Test;

/** CSP 조립 단위 테스트 — 스토리지 주소가 어떻게 출처 표현식이 되는지. */
class ContentSecurityPolicyTests {

    @Test
    void storageOriginIsAllowedForImagesAndMediaOnly() {
        String csp = ContentSecurityPolicy.forDashboard(URI.create("http://192.168.0.10:9000"));

        assertThat(csp).contains("img-src 'self' http://192.168.0.10:9000",
                "media-src 'self' blob: http://192.168.0.10:9000");
        assertThat(csp).contains("script-src 'self';", "connect-src 'self';");
    }

    @Test
    void originDropsPathQueryAndDefaultPort() {
        assertThat(ContentSecurityPolicy.origin(URI.create("HTTPS://s3.example.com/bucket/key?X-Amz=1")))
                .isEqualTo("https://s3.example.com");
        assertThat(ContentSecurityPolicy.origin(URI.create("http://[::1]:9000/")))
                .isEqualTo("http://[::1]:9000");
    }

    @Test
    void noStorageMeansSelfOnly() {
        assertThat(ContentSecurityPolicy.forDashboard(null)).contains("img-src 'self';", "media-src 'self' blob:;");
    }

    @Test
    void nonHttpEndpointFailsFast() {
        assertThatThrownBy(() -> ContentSecurityPolicy.origin(URI.create("localhost:9000")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ContentSecurityPolicy.origin(URI.create("ftp://host/")))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
