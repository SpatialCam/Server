package com.spatialcam.server.web;

import java.net.URI;
import java.util.Locale;

/**
 * 웹 대시보드에 붙일 Content-Security-Policy 값.
 *
 * <p>프론트엔드가 실수(인라인 스크립트, 외부 CDN, 런타임 style 주입 등)를 해도 브라우저가 실행을 거부하게
 * <b>서버가</b> 정책을 강제한다. 허용하는 외부 출처는 오브젝트 스토리지 하나뿐 — 썸네일·클립은 presigned URL 로
 * 스토리지에서 브라우저로 직접 오기 때문이다 (img-src, media-src).
 *
 * <p>같은 출처 SSE(EventSource)·fetch 는 connect-src 'self' 로 충분하다.
 */
public final class ContentSecurityPolicy {

    private ContentSecurityPolicy() {
    }

    /**
     * @param storageEndpoint 브라우저가 presigned URL 로 접속하는 스토리지 주소 (S3 public endpoint). null 이면 'self' 만
     */
    public static String forDashboard(URI storageEndpoint) {
        String storage = storageEndpoint == null ? "" : " " + origin(storageEndpoint);
        return String.join("; ",
                "default-src 'self'",
                "script-src 'self'",
                "style-src 'self'",
                "img-src 'self'" + storage,
                "media-src 'self' blob:" + storage,   // blob: = hls.js 의 MSE(체류 전체 영상 재생 목록, 워커는 끔)
                "connect-src 'self'",
                "object-src 'none'",
                "base-uri 'self'",
                "frame-ancestors 'none'",
                "form-action 'self'");
    }

    /**
     * scheme://host[:port] 만 남긴다 (경로·쿼리 제거). CSP 출처 표현식에 경로가 들어가면 그 경로 아래로만 허용돼
     * presigned URL(버킷/키 경로)이 막힐 수 있다. 잘못된 설정은 기동 시점에 실패시킨다.
     */
    static String origin(URI uri) {
        String scheme = uri.getScheme();
        if (scheme == null || uri.getHost() == null
                || !(scheme.equalsIgnoreCase("http") || scheme.equalsIgnoreCase("https"))) {
            throw new IllegalArgumentException("storage endpoint must be an absolute http(s) URL: " + uri);
        }
        return scheme.toLowerCase(Locale.ROOT) + "://" + uri.getHost()
                + (uri.getPort() == -1 ? "" : ":" + uri.getPort());
    }
}
