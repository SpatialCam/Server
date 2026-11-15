package com.spatialcam.server.auth;

import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.web.bind.annotation.*;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

/**
 * POST /api/auth/login — 토큰 발급 (공개).
 * GET  /api/auth/me    — 토큰 주인 확인 (Bearer 필수). 대시보드가 저장된 토큰의 유효성을 확인할 때 쓴다.
 */
@RestController
@RequiredArgsConstructor
@RequestMapping("/api/auth")
public class AuthController {
    private final AuthService auth;

    public record LoginRequest(String username, String password) {
    }

    /** OAuth2 토큰 응답 */
    public record LoginResponse(String access_token, String token_type, long expires_in) {}

    public record MeResponse(String username, List<String> roles){
    }

    @PostMapping("/login")
    public ResponseEntity<?> login(@RequestBody LoginRequest req){
        if(req == null || isBlank(req.username()) || isBlank(req.password())){
            return problem(HttpStatus.BAD_REQUEST, "username and password are required");
        }
        return auth.login(req.username(), req.password())
                .<ResponseEntity<?>>map(t -> ResponseEntity.ok(new LoginResponse(
                        t.value(), "Bearer",
                        Math.max(0, Duration.between(Instant.now(), t.expiresAt()).toSeconds()))))
                // 없는 아이디 / 틀린 비밀번호 구분 없이 같은 응답
                .orElseGet(() -> problem(HttpStatus.UNAUTHORIZED, "invalid username or password"));
    }

    @GetMapping("/me")
    public MeResponse me(Authentication authentication){
        return new MeResponse(authentication.getName(),
                authentication.getAuthorities().stream().map(GrantedAuthority::getAuthority).toList());

    }

     private static ResponseEntity<ProblemDetail> problem(HttpStatus status, String detail) {
        return ResponseEntity.status(status).body(ProblemDetail.forStatusAndDetail(status, detail));
    }

    private static boolean isBlank(String str){
        return str == null || str.isBlank();
    }
}