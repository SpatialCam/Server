package com.spatialcam.server.auth;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.convert.converter.Converter;
import org.springframework.http.HttpMethod;
import org.springframework.security.authentication.AbstractAuthenticationToken;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.crypto.factory.PasswordEncoderFactories;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationConverter;
import org.springframework.security.oauth2.server.resource.authentication.JwtGrantedAuthoritiesConverter;
import org.springframework.security.web.SecurityFilterChain;

/**
 * REST API 보안 (서블릿, 8080). 엣지 gRPC(Netty, 50051)는 이 필터 체인을 거치지 않는다.
 *
 * <ul>
 *   <li>stateless: 서버에 세션을 두지 않는다 — 요청마다 토큰만으로 인증 (SRS 확장성 NFR "무상태 아키텍처")</li>
 *   <li>CSRF 비활성: 인증 정보가 쿠키가 아니라 Authorization 헤더에 실리므로 브라우저가 자동으로 붙이지 않는다
 *       → CSRF 공격의 전제(자동 첨부되는 자격 증명)가 없다</li>
 *   <li>/api/auth/login 만 공개, 나머지 /api/** 는 Bearer 토큰 필수. /api 밖(4d 대시보드 정적 파일)은 공개</li>
 * </ul>
 */
@Configuration(proxyBeanMethods = false)
public class SecurityConfig {

    /** 토큰의 roles 클레임 -> ROLE_ 권한. */
    static final String ROLES_CLAIM = "roles";

    @Bean
    SecurityFilterChain apiSecurity(HttpSecurity http, JwtDecoder jwtDecoder){
        http
                .csrf(AbstractHttpConfigurer::disable)
                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .httpBasic(AbstractHttpConfigurer::disable)
                .formLogin(AbstractHttpConfigurer::disable)
                .logout(AbstractHttpConfigurer::disable)
                .authorizeHttpRequests(a -> a
                        .requestMatchers(HttpMethod.POST, "/api/auth/login").permitAll()
                        .requestMatchers("/api/**").authenticated()
                        .anyRequest().permitAll())
                // 토큰 없음, 위조, 만료 -> 401 + "WWW-Authenticate: Bearer ..." (RFC 6750)
                .oauth2ResourceServer(o -> o.jwt(j -> j
                        .decoder(jwtDecoder)
                        .jwtAuthenticationConverter(jwtAuthenticationConverter())));
        return http.build();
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
