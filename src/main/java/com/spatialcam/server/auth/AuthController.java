package com.spatialcam.server.auth;

import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.web.bind.annotation.*;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

/**
 * POST /api/auth/signup — 가입 (공개). 201, 토큰·쿠키 없음 → 이어서 로그인.
 * POST /api/auth/recovery — 비밀번호 찾기 (공개). 카메라 아이디 + 기기 비밀번호 → 재설정 토큰(10분).
 * POST /api/auth/password-reset — 재설정 토큰 + 새 비밀번호 (공개). 204, 기존 로그인 토큰은 모두 무효.
 * POST /api/auth/login  — 토큰 발급 (공개). body 에 토큰 + 대시보드용 HttpOnly 인증 쿠키.
 * POST /api/auth/password — 비밀번호 변경 (인증 필수, 쿠키면 CSRF). 200 + 새 토큰·쿠키, 다른 로그인 토큰은 모두 무효.
 * POST /api/auth/logout — 인증 쿠키 삭제 (공개, 쿠키로 호출하면 CSRF 토큰 필요).
 * GET  /api/auth/me     — 자격 증명 주인 확인 (인증 필수) + CSRF 토큰 쿠키 발급.
 */
@RestController
@RequiredArgsConstructor
@RequestMapping("/api/auth")
public class AuthController {
    private static final String ROLE_PREFIX = "ROLE_";

    private final AuthService auth;
    private final AuthCookies cookies;

    public record LoginRequest(String username, String password) {
    }

    /** OAuth2 토큰 응답 */
    public record LoginResponse(String access_token, String token_type, long expires_in) {}

    public record MeResponse(String username, List<String> roles){
    }

    /** role 필드는 없다 — 요청에 "role" 이 와도 Jackson 이 무시하고, 서비스는 항상 USER 로 만든다. */
    public record SignupRequest(String username, String password, Boolean privacyConsent) {
    }

    public record SignupResponse(String username) {
    }

    /** 규칙 검사·중복 확인은 서비스가 한다 (위반 → 400, 중복 → 409; ApiExceptionHandler). */
    @PostMapping("/signup")
    public ResponseEntity<?> signup(@RequestBody SignupRequest req) {
        if (req == null) {
            return problem(HttpStatus.BAD_REQUEST, "request body is required");
        }
        auth.signup(req.username(), req.password(), Boolean.TRUE.equals(req.privacyConsent()));
        return ResponseEntity.status(HttpStatus.CREATED).body(new SignupResponse(req.username()));
    }

    public record RecoveryRequest(String cameraId, String deviceSecret) {
    }

    public record RecoveryResponse(String username, String resetToken, long expiresIn) {
    }

    public record PasswordResetRequest(String resetToken, String newPassword) {
    }

    /** 실패 이유(없는 카메라 / 주인 없음 / 틀린 비밀번호)는 응답으로 구분되지 않는다. */
    @PostMapping("/recovery")
    public ResponseEntity<?> recovery(@RequestBody RecoveryRequest req, HttpServletRequest http) {
        if (req == null) {
            return problem(HttpStatus.BAD_REQUEST, "request body is required");
        }
        return auth.recover(req.cameraId(), req.deviceSecret(), http.getRemoteAddr())
                .<ResponseEntity<?>>map(r -> ResponseEntity.ok(
                        new RecoveryResponse(r.username(), r.resetToken(), r.resetTtl().toSeconds())))
                .orElseGet(() -> problem(HttpStatus.BAD_REQUEST, "invalid camera id or device secret"));
    }

    /**
     * 성공해도 쿠키를 주지 않는다 — 새 비밀번호로 로그인해서 받는다 (쿠키 발급 경로는 로그인, 예외는 로그인한 사용자의
     * 비밀번호 변경 하나 — {@link #changePassword} 참고).
     */
    @PostMapping("/password-reset")
    public ResponseEntity<?> passwordReset(@RequestBody PasswordResetRequest req) {
        if (req == null) {
            return problem(HttpStatus.BAD_REQUEST, "request body is required");
        }
        auth.resetPassword(req.resetToken(), req.newPassword());
        return ResponseEntity.noContent().build();
    }

    /**
     * body 의 access_token 은 기존 API 클라이언트(Bearer)용으로 유지한다. 대시보드는 쿠키만 쓰고 body 의 토큰은
     * 버린다(프론트 보안 규칙). 쿠키 Max-Age 는 토큰 남은 수명과 같다 — 둘이 같이 만료된다.
     */
    @PostMapping("/login")
    public ResponseEntity<?> login(@RequestBody LoginRequest req, HttpServletRequest http){
        if(req == null || isBlank(req.username()) || isBlank(req.password())){
            return problem(HttpStatus.BAD_REQUEST, "username and password are required");
        }
        // 클라이언트 IP: server.forward-headers-strategy=native — 내부망 peer(nginx)가 보낸 X-Forwarded-For 만 믿는다
        return auth.login(req.username(), req.password(), http.getRemoteAddr())
                .<ResponseEntity<?>>map(this::issued)
                // 없는 아이디 / 틀린 비밀번호 구분 없이 같은 응답
                .orElseGet(() -> problem(HttpStatus.UNAUTHORIZED, "invalid username or password"));
    }

    public record PasswordChangeRequest(String currentPassword, String newPassword) {
    }

    /**
     * 로그인한 사용자의 비밀번호 변경. 인증 필수(공개 경로 아님), 쿠키로 호출하면 CSRF 헤더 필요(기존 /api 규칙 그대로).
     * 성공하면 그 전에 발급된 로그인 토큰은 모두 무효가 되고(다른 세션이 끊긴다), 이 요청에는 로그인과 같은 모양으로 새 토큰을 준다.
     *
     * <p><b>쿠키 발급 경로의 예외</b>: 원칙은 "인증 쿠키는 로그인에서만 발급"(가입·재설정은 주지 않는다)이다. 여기는 두 번째
     * 경로다 — 변경이 호출한 세션의 토큰까지 무효로 만들기 때문에, 새 쿠키가 없으면 비밀번호를 바꾼 사람도 즉시 로그아웃된다.
     * 이 요청은 방금 현재 비밀번호를 검증했으므로 로그인과 같은 강도의 증명이고, 쿠키 속성·수명도 로그인과 같은 {@link #issued}
     * 하나로 만든다(사용자 결정 12-03: 안 A). 재설정은 기기 비밀번호 경로라 여전히 쿠키를 주지 않는다.
     */
    @PostMapping("/password")
    public ResponseEntity<?> changePassword(Authentication authentication, @RequestBody PasswordChangeRequest req,
                                            HttpServletRequest http) {
        if (req == null) {
            return problem(HttpStatus.BAD_REQUEST, "request body is required");
        }
        return issued(auth.changePassword(authentication.getName(), req.currentPassword(), req.newPassword(),
                http.getRemoteAddr()));
    }

    /** 로그인 토큰 응답: body(Bearer 클라이언트용) + 같은 토큰의 HttpOnly 쿠키. 쿠키 Max-Age = 토큰 남은 수명. */
    private ResponseEntity<?> issued(TokenService.IssuedToken t) {
        long expiresIn = Math.max(0, Duration.between(Instant.now(), t.expiresAt()).toSeconds());
        return ResponseEntity.ok()
                .header(HttpHeaders.SET_COOKIE, cookies.issue(t.value(), Duration.ofSeconds(expiresIn)).toString())
                .body(new LoginResponse(t.value(), "Bearer", expiresIn));
    }

    /**
     * 쿠키를 지운다. JWT 는 무상태라 서버에서 토큰 자체를 즉시 폐기할 수는 없다 — 이미 복사된 토큰은 만료(TTL)까지
     * 유효하다. 브라우저에서는 HttpOnly 라 JS 가 복사할 수 없으므로, 쿠키를 지우면 그 브라우저의 로그인은 끝난다.
     */
    @PostMapping("/logout")
    public ResponseEntity<Void> logout() {
        return ResponseEntity.noContent()
                .header(HttpHeaders.SET_COOKIE, cookies.clear().toString())
                .build();
    }

    /**
     * 대시보드는 HttpOnly 쿠키를 읽을 수 없어서, 새로고침 후 로그인 상태를 이 응답으로 안다 (200 = 로그인, 401 = 아님).
     *
     * <p>CSRF 토큰은 지연 로딩(deferred)이라 누군가 값을 읽기 전에는 쿠키가 발급되지 않는다. 여기서 읽어서
     * "me 를 호출하면 XSRF-TOKEN 쿠키가 생긴다"를 대시보드와의 계약으로 만든다 (앱 시작·로그인 직후 호출).
     */
    @GetMapping("/me")
    public MeResponse me(Authentication authentication, CsrfToken csrfToken){
        csrfToken.getToken();
        return new MeResponse(authentication.getName(), roles(authentication));
    }

    /**
     * 역할(ROLE_*)만. Spring Security 7 은 인증 수단을 기록하는 FactorGrantedAuthority(FACTOR_BEARER 등, MFA 용)를
     * 권한 목록에 자동으로 넣는다 — 그건 "어떻게 인증했나"이지 역할이 아니고, 클라이언트에 내보낼 이유도 없다.
     */
    private static List<String> roles(Authentication authentication) {
        return authentication.getAuthorities().stream()
                .map(GrantedAuthority::getAuthority)
                .filter(a -> a.startsWith(ROLE_PREFIX))
                .toList();
    }

     private static ResponseEntity<ProblemDetail> problem(HttpStatus status, String detail) {
        return ResponseEntity.status(status).body(ProblemDetail.forStatusAndDetail(status, detail));
    }

    private static boolean isBlank(String str){
        return str == null || str.isBlank();
    }
}
