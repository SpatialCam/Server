package com.spatialcam.server.stream;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;

import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import com.spatialcam.server.auth.CurrentUser;

/**
 * GET /api/stream — 실시간 변경 신호 (text/event-stream). USER 만 (SecurityConfig). 브라우저 EventSource 는 인증 쿠키를
 * 자동으로 싣고, API 클라이언트·테스트는 Bearer 헤더로도 열 수 있다.
 *
 * <p>이벤트(data 는 JSON, 식별자만): {@code unknown.created}, {@code unknown.updated}, {@code profile.changed},
 * {@code event.created}, {@code event.updated}. {@code event.updated {eventId, cameraId}} 는 그 피드 항목이 바뀌었다는 뜻 —
 * 클립 도착(clip 링크가 생김)과 스냅샷 저장(UNKNOWN_DETECTED 의 snapshotUrl 이 생김, 같은 때 unknown.updated 도 감) 때 보낸다.
 * 하트비트는 주석 줄(": ping") — EventSource 가 알아서 무시한다. 재연결 시 클라이언트는 목록 전체를 다시 받는다
 * (서버는 놓친 신호를 다시 보내지 않는다).
 *
 * <ul>
 *   <li>수명 = min(최대 수명 30분, 로그인 토큰 남은 수명): 토큰이 만료된 뒤에도 스트림이 열려 있지 않게. 끝나면
 *       브라우저가 자동 재연결하고, 토큰이 만료됐으면 그 재연결이 401 → 로그인 화면.</li>
 *   <li>상한 초과 → 429 + Retry-After. EventSource 는 200 이 아닌 응답에서 재연결을 멈추므로 클라이언트가 처리해야 한다.</li>
 *   <li>{@code X-Accel-Buffering: no}: 앞단 nginx 가 이 응답을 버퍼링하지 않게 (배포 설정의 proxy_buffering off 와 이중으로).</li>
 * </ul>
 */
@RestController
@RequiredArgsConstructor
public class StreamController {

    /** 브라우저가 끊긴 뒤 재연결까지 기다리는 시간 (SSE retry 필드). */
    static final Duration RECONNECT_DELAY = Duration.ofSeconds(3);
    static final String RETRY_AFTER_SECONDS = "10";

    private final StreamRegistry registry;
    private final StreamProperties props;

    @GetMapping(path = "/api/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public ResponseEntity<SseEmitter> stream(Authentication auth) throws IOException {
        long userId = CurrentUser.id(auth);
        Duration timeout = lifetime(CurrentUser.tokenExpiresAt(auth), Instant.now(), props.maxDuration());
        SseEmitter emitter;
        try {
            emitter = registry.open(userId, timeout);
        } catch (StreamRegistry.TooManyStreamsException e) {
            return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                    .header(HttpHeaders.RETRY_AFTER, RETRY_AFTER_SECONDS).build();
        }
        // 첫 줄을 바로 보내 응답 헤더를 내보낸다 — 안 보내면 첫 신호가 올 때까지 브라우저의 onopen 이 늦어질 수 있다
        emitter.send(SseEmitter.event().comment("connected").reconnectTime(RECONNECT_DELAY.toMillis()));
        return ResponseEntity.ok()
                .header("X-Accel-Buffering", "no")
                .contentType(MediaType.TEXT_EVENT_STREAM)
                .body(emitter);
    }

    /** min(최대 수명, 토큰 남은 수명). 최소 1초 — 0 이하면 SseEmitter 가 "무제한" 으로 해석하기 때문. */
    static Duration lifetime(Instant tokenExpiresAt, Instant now, Duration max) {
        Duration remaining = Duration.between(now, tokenExpiresAt);
        Duration chosen = remaining.compareTo(max) < 0 ? remaining : max;
        return chosen.compareTo(Duration.ofSeconds(1)) < 0 ? Duration.ofSeconds(1) : chosen;
    }
}
