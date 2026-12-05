package com.spatialcam.server.auth;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.crypto.factory.PasswordEncoderFactories;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationConverter;
import org.springframework.security.oauth2.server.resource.authentication.JwtGrantedAuthoritiesConverter;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.csrf.CookieCsrfTokenRepository;
import org.springframework.security.web.csrf.CsrfFilter;
import org.springframework.security.web.header.writers.ReferrerPolicyHeaderWriter.ReferrerPolicy;
import org.springframework.security.web.util.matcher.AndRequestMatcher;
import org.springframework.security.web.util.matcher.RequestMatcher;

import com.spatialcam.server.storage.S3Config;
import com.spatialcam.server.storage.S3Properties;
import com.spatialcam.server.web.ContentSecurityPolicy;

import jakarta.servlet.DispatcherType;
import jakarta.servlet.http.HttpServletRequest;

/**
 * REST API·웹 대시보드 보안 (서블릿, 8080). 엣지 gRPC(Netty, 50051)는 이 필터 체인을 거치지 않는다.
 * 별도 management 포트(8081, actuator)의 자식 컨텍스트에도 이 체인이 걸린다 — /actuator/** 는 마지막 규칙 permitAll 에 해당하고,
 * 그 포트를 막는 것은 네트워크다(publish 안 함, ManagementPortGuard·ManagementExposureTests).
 * gRPC 쪽에 Spring Boot 가 자동으로 거는 JWT 인증(GrpcServerOAuth2ResourceServerAutoConfiguration)은 application.properties
 * 에서 의도적으로 제외했다 — 사람용 JWT 는 기기 인증 수단이 아니다. 엣지는 TLS + 기기 자격 증명으로 별도 단계에서 인증한다.
 *
 * <ul>
 *   <li>stateless: 서버에 세션을 두지 않는다 — 요청마다 JWT 만으로 인증 (SRS 확장성 NFR "무상태 아키텍처").
 *       쿠키는 세션 id 가 아니라 JWT 를 담는 그릇일 뿐이다.</li>
 *   <li>자격 증명 두 가지: Authorization: Bearer 헤더(API 클라이언트·테스트) 또는 HttpOnly 인증 쿠키(대시보드).
 *       헤더가 있으면 헤더만 본다. 쿠키는 CSRF 검사를 통과한 뒤 {@link CookieTokenFilter} 가 헤더로 올려 준다.</li>
 *   <li>CSRF: <b>쿠키가 자격 증명인 요청에만</b> 적용. 브라우저가 자동으로 붙이는 건 쿠키뿐이라 CSRF 의 전제가
 *       거기에만 있다. Bearer 헤더 요청은 다른 사이트가 헤더를 붙일 수 없으므로(CORS 미허용) 제외 — 4b 의
 *       "헤더 인증이라 CSRF 불필요" 판단은 헤더 경로에 대해서는 그대로 유효하다.
 *       SameSite=Strict 가 1차, CSRF 토큰이 2차 방어(심층 방어).</li>
 *   <li>보안 헤더: CSP·Referrer-Policy·Permissions-Policy 를 모든 응답에 붙인다. 기본 헤더(nosniff,
 *       X-Frame-Options: DENY, Cache-Control)는 Spring Security 기본값 유지.</li>
 *   <li>공개 인증 경로({@link AuthPaths#PUBLIC})만 공개, /api/admin/** 는 ADMIN, /api/cameras·unknowns·profiles 는 USER,
 *       나머지 /api/** 는 인증 필수. /api 밖(대시보드 정적 파일)은 공개.</li>
 * </ul>
 */
@Configuration(proxyBeanMethods = false)
public class SecurityConfig {

    /** 토큰의 roles 클레임 -> ROLE_ 권한. */
    static final String ROLES_CLAIM = "roles";

    @Bean
    SecurityFilterChain apiSecurity(HttpSecurity http, JwtDecoder jwtDecoder, S3Properties s3) {
        RequestMatcher cookieCredentialed = SecurityConfig::isCookieCredentialed;
        http
                .csrf(c -> c
                        // SPA 방식: XSRF-TOKEN 쿠키(JS 가 읽음) 값을 X-XSRF-TOKEN 헤더로 되돌려 보낸다 (Spring Security 7.0+)
                        .spa()
                        // spa() 의 저장소와 같지만 SameSite=Strict 를 추가 — spa() 뒤에 둬야 덮어쓴다
                        .csrfTokenRepository(csrfTokenRepository())
                        // 검사 대상 = 상태 변경 메서드(POST/PUT/PATCH/DELETE) ∧ 쿠키가 자격 증명인 요청
                        .requireCsrfProtectionMatcher(new AndRequestMatcher(
                                CsrfFilter.DEFAULT_CSRF_MATCHER, cookieCredentialed)))
                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .httpBasic(AbstractHttpConfigurer::disable)
                .formLogin(AbstractHttpConfigurer::disable)
                // 로그아웃은 AuthController 가 쿠키를 지우는 것으로 끝 (서버에 지울 세션이 없다)
                .logout(AbstractHttpConfigurer::disable)
                .headers(h -> h
                        .contentSecurityPolicy(csp -> csp.policyDirectives(
                                ContentSecurityPolicy.forDashboard(S3Config.browserOrigin(s3))))
                        .referrerPolicy(r -> r.policy(ReferrerPolicy.NO_REFERRER))
                        .permissionsPolicyHeader(p -> p.policy("camera=(), microphone=(), geolocation=()")))
                // 순서가 핵심: CsrfFilter 가 원래 요청(쿠키)을 검사한 뒤에만 쿠키 → Bearer 헤더 (CookieTokenFilter javadoc)
                .addFilterAfter(new CookieTokenFilter(), CsrfFilter.class)
                .authorizeHttpRequests(a -> a
                        // 비동기 디스패치(SSE 완료·타임아웃 때 서블릿이 다시 부르는 것)는 원래 요청이 이미 인가를 통과했다.
                        // 여기서 다시 인가하면 그 시점엔 인증 정보가 없어 이미 커밋된 응답에 403 을 쓰려다 오류 로그가 난다.
                        .dispatcherTypeMatchers(DispatcherType.ASYNC).permitAll()
                        .requestMatchers(HttpMethod.POST, AuthPaths.publicPaths()).permitAll()
                        // 운영자: 기기 출고만. 사용자: 카메라 등록·조회. 서로의 영역에 들어가지 못한다
                        // (운영자는 카메라를 소유하지 않는다 → 얼굴 데이터 접근 경로가 생기지 않는다, 4d-1c 에서 마저 막음)
                        .requestMatchers("/api/admin/**").hasRole("ADMIN")
                        .requestMatchers("/api/cameras", "/api/cameras/**").hasRole("USER")
                        // 얼굴 데이터(후보·프로필)는 카메라 소유자만 — 운영자 계정으로는 볼 수 없다 (최소 권한)
                        .requestMatchers("/api/unknowns", "/api/unknowns/**",
                                "/api/profiles", "/api/profiles/**", "/api/events", "/api/events/**",
                                "/api/stream", "/api/search", "/api/search/**").hasRole("USER")
                        .requestMatchers("/api/**").authenticated()
                        .anyRequest().permitAll())
                // 토큰 없음, 위조, 만료 -> 401 + "WWW-Authenticate: Bearer ..." (RFC 6750) — 헤더든 쿠키든 같은 검증
                // resolver 는 기본값(헤더) 그대로 — 쿠키를 여기서 읽으면 resource server 가 그 요청을 CSRF 면제로 만든다
                .oauth2ResourceServer(o -> o
                        .jwt(j -> j
                                .decoder(jwtDecoder)
                                .jwtAuthenticationConverter(jwtAuthenticationConverter())));
        return http.build();
    }

    /**
     * 쿠키가 자격 증명 역할을 하는 요청: Authorization 헤더 없음 ∧ 인증 쿠키가 실림 ∧ CSRF 면제 경로(로그인·가입)가 아님.
     *
     * <p>로그인·가입 제외 이유({@link AuthPaths}): (1) 무효 쿠키가 남은 상태에서는 아직 CSRF 토큰이 없어 재로그인·가입이
     * 막힌다 (2) 로그인 CSRF(공격자 계정으로 로그인시키기)는 JSON 본문 요구로 이미 막힌다 — 다른 사이트의 HTML form 은
     * application/json 을 보낼 수 없고, fetch 로 보내려면 CORS preflight 가 필요한데 허용하지 않는다(→ 415/차단).
     */
    static boolean isCookieCredentialed(HttpServletRequest request) {
        return !CookieTokenFilter.hasAuthorizationHeader(request)
                && AuthCookies.read(request).isPresent()
                && !AuthPaths.csrfExempt(request);
    }

    /** XSRF-TOKEN 쿠키: SPA 가 읽어 헤더로 보내야 하므로 HttpOnly 아님. 토큰 자체는 비밀이 아니라 "같은 출처" 증명용. */
    private static CookieCsrfTokenRepository csrfTokenRepository() {
        CookieCsrfTokenRepository repository = CookieCsrfTokenRepository.withHttpOnlyFalse();
        repository.setCookieCustomizer(cookie -> cookie.sameSite("Strict"));
        return repository;
    }

    private static JwtAuthenticationConverter jwtAuthenticationConverter() {
        JwtGrantedAuthoritiesConverter authorities = new JwtGrantedAuthoritiesConverter();
        authorities.setAuthoritiesClaimName(ROLES_CLAIM);
        authorities.setAuthorityPrefix("ROLE_");
        JwtAuthenticationConverter converter = new JwtAuthenticationConverter();
        converter.setJwtGrantedAuthoritiesConverter(authorities);
        return converter;
    }

    /** "{bcrypt}..." 형식으로 저장 - 접두어가 알고리즘을 기록해 나중에 교체해도 기존 해시와 공존. */
    @Bean
    PasswordEncoder passwordEncoder() {
        return PasswordEncoderFactories.createDelegatingPasswordEncoder();
    }
}
