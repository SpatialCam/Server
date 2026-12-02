package com.spatialcam.server.auth;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import com.spatialcam.server.common.TextNormalizer;
import com.spatialcam.server.common.TooManyAttemptsException;

/**
 * 실패한 인증 시도 제한(로그인·비밀번호 찾기·카메라 등록 — 중복 요청 계획 A, 사용자 승인 12-02). 무차별 대입과 bcrypt CPU 소모를 막는다.
 *
 * <p><b>3겹 카운터</b>: 쌍(엄격, 예: username+IP) · 대상(느슨, username) · IP(넓게). 보통의 오타·한 IP 의 공격은 쌍에서, 여러 IP 로
 * 나눈 공격은 대상 한도에서, 한 IP 가 아이디를 바꿔 가며 찌르는 것은 IP 한도에서 걸린다. 대상 한도가 쌍보다 높아 남이 일부러 피해자
 * 계정을 잠그기 어렵다.
 * <ul>
 *   <li><b>실패만 센다</b> — 연타·여러 탭 로그인은 잠기지 않는다. 성공하면 쌍·대상 카운터를 지운다(IP 카운터는 그대로).</li>
 *   <li><b>없는 아이디·카메라도 똑같이 센다</b> — 존재와 무관하게 같은 시점에 잠겨, 잠금으로 계정을 알아낼 수 없다.</li>
 *   <li><b>잠겨 있으면 bcrypt 전에 429</b>({@link #check}) — 잠금 중엔 맞는 비밀번호도 거절(다르게 답하면 잠금 중에도 추측이 된다).</li>
 *   <li>고정 창(그 카운터의 첫 실패부터) 안에서 max 번 실패하면 lockout 동안 잠긴다. 잠금이 끝나면 카운터는 새로 시작.</li>
 *   <li>비교 키는 정규화(NFC·보이지 않는 글자 제거·소문자) — 대소문자 바꿔 치기로 카운터를 우회하지 못하게. 대소문자만 다른 두 계정
 *       ("Alice"/"alice")은 카운터를 같이 쓴다(보수적인 쪽). 키 길이는 {@value #MAX_KEY_CHARS}자에서 자른다(긴 입력으로 메모리를 쓰지 못하게).</li>
 * </ul>
 *
 * <p><b>저장</b>: 인메모리(단일 인스턴스 배포, nginx IP 한도가 바깥층). 재시작하면 초기화되고 서버가 여러 대면 따로 센다 — 한계로
 * 문서화. 상한({@link AttemptProperties#maxEntries()})을 넘으면 끝난 카운터부터, 그래도 넘으면 잠기지 않은 오래된 것부터 버린다.
 *
 * <p><b>동시성</b>: check 와 failed 사이에 동시에 들어온 요청은 모두 bcrypt 까지 간다 — 한 번에 몰린 요청 수만큼 한도를 넘을 수 있다
 * (nginx 의 IP 요청 한도가 그 폭을 막는다). 카운터 하나의 갱신은 원자적이다(ConcurrentHashMap.compute).
 *
 * <p><b>로그</b>: 잠금이 <b>시작될 때만</b> INFO 1줄(경로·카운터 종류·username/cameraId/userId — 기존 실패 로그와 같은 수준). IP 는
 * 남기지 않는다(nginx 접근 로그에 있다). 잠금 중 거절은 남기지 않는다(로그 홍수 방지).
 */
@Component
public class AttemptLimiter {

    private static final Logger log = LoggerFactory.getLogger(AttemptLimiter.class);

    static final int MAX_KEY_CHARS = 128;

    public enum Scope { LOGIN, RECOVERY, CLAIM }

    private enum Kind { PAIR, SUBJECT, IP }

    /**
     * 한 시도의 세 키(정규화 전 값). subject 는 로그에 남겨도 되는 값(username·cameraId·userId)이어야 한다.
     *
     * @param pairWith 쌍의 다른 쪽(로그인·찾기는 IP, 등록은 cameraId)
     */
    public record Keys(String subject, String pairWith, String ip) {
    }

    private static final class Counter {
        Instant windowStart;
        int failures;
        Instant lockedUntil;

        Counter(Instant windowStart) {
            this.windowStart = windowStart;
        }
    }

    private final AttemptProperties properties;
    private final Clock clock;
    private final Map<String, Counter> counters = new ConcurrentHashMap<>();

    @Autowired
    public AttemptLimiter(AttemptProperties properties) {
        this(properties, Clock.systemUTC());
    }

    AttemptLimiter(AttemptProperties properties, Clock clock) {
        this.properties = properties;
        this.clock = clock;
    }

    /**
     * 시도 전에 부른다(bcrypt 전). 세 카운터 중 하나라도 잠겨 있으면 가장 늦게 풀리는 것까지 남은 시간으로 거절.
     *
     * @throws TooManyAttemptsException 잠김 (→ 429)
     */
    public void check(Scope scope, Keys keys) {
        Instant now = clock.instant();
        Duration longest = Duration.ZERO;
        for (Kind kind : Kind.values()) {
            Counter c = counters.get(key(scope, kind, keys));
            if (c == null) {
                continue;
            }
            Instant until;
            synchronized (c) {
                until = c.lockedUntil;
            }
            if (until != null && now.isBefore(until)) {
                Duration left = Duration.between(now, until);
                if (left.compareTo(longest) > 0) {
                    longest = left;
                }
            }
        }
        if (!longest.isZero()) {
            long seconds = (longest.toMillis() + 999) / 1000;   // 올림
            throw new TooManyAttemptsException(Math.max(1, seconds));
        }
    }

    /** 실패한 시도 하나를 세 카운터에 더한다. 한도에 닿은 카운터는 잠근다. */
    public void failed(Scope scope, Keys keys) {
        Instant now = clock.instant();
        AttemptProperties.Scope limits = limits(scope);
        for (Kind kind : Kind.values()) {
            AttemptProperties.Limit limit = switch (kind) {
                case PAIR -> limits.pair();
                case SUBJECT -> limits.subject();
                case IP -> limits.ip();
            };
            String key = key(scope, kind, keys);
            if (!counters.containsKey(key) && counters.size() >= properties.maxEntries()) {
                evict(now);
            }
            boolean[] lockedNow = new boolean[1];
            counters.compute(key, (k, c) -> {
                if (c == null || expired(c, now, limit.window())) {
                    c = new Counter(now);
                }
                synchronized (c) {
                    if (c.lockedUntil != null && now.isBefore(c.lockedUntil)) {
                        return c;   // 이미 잠김(check 와 동시에 들어온 요청) — 잠금을 늘리지 않는다
                    }
                    c.failures++;
                    if (c.failures >= limit.max()) {
                        c.lockedUntil = now.plus(limits.lockout());
                        lockedNow[0] = true;
                    }
                }
                return c;
            });
            if (lockedNow[0]) {
                log.info("{} attempts locked for {}: {} limit reached{}", scope.name().toLowerCase(Locale.ROOT),
                        limits.lockout(), kind.name().toLowerCase(Locale.ROOT),
                        kind == Kind.IP ? "" : " subject='" + normalize(keys.subject()) + "'");
            }
        }
    }

    /** 성공한 시도 — 쌍·대상 카운터를 지운다(IP 카운터는 남긴다: 한 IP 가 성공 한 번으로 아이디 바꿔 치기 카운터를 비우지 못하게). */
    public void succeeded(Scope scope, Keys keys) {
        counters.remove(key(scope, Kind.PAIR, keys));
        counters.remove(key(scope, Kind.SUBJECT, keys));
    }

    /** 카운터 수(관찰·테스트용). */
    int size() {
        return counters.size();
    }

    private AttemptProperties.Scope limits(Scope scope) {
        return switch (scope) {
            case LOGIN -> properties.login();
            case RECOVERY -> properties.recovery();
            case CLAIM -> properties.claim();
        };
    }

    /** 창이 지났고 잠겨 있지도 않다(또는 잠금이 끝났다) — 새로 시작. */
    private static boolean expired(Counter c, Instant now, Duration window) {
        synchronized (c) {
            if (c.lockedUntil != null) {
                return !now.isBefore(c.lockedUntil);
            }
            return !now.isBefore(c.windowStart.plus(window));
        }
    }

    /** 상한 초과: 끝난 카운터를 지우고, 그래도 넘으면 잠기지 않은 오래된 것부터 10%(잠긴 것은 마지막에). */
    private void evict(Instant now) {
        Duration longestWindow = longestWindow();
        counters.entrySet().removeIf(e -> {
            Counter c = e.getValue();
            synchronized (c) {
                return c.lockedUntil != null ? !now.isBefore(c.lockedUntil)
                        : !now.isBefore(c.windowStart.plus(longestWindow));
            }
        });
        int excess = counters.size() - properties.maxEntries() * 9 / 10;
        if (excess <= 0) {
            return;
        }
        List<Map.Entry<String, Counter>> entries = new ArrayList<>(counters.entrySet());
        entries.sort(Comparator.comparing((Map.Entry<String, Counter> e) -> isLocked(e.getValue(), now))
                .thenComparing(e -> windowStart(e.getValue())));
        for (int i = 0; i < excess && i < entries.size(); i++) {
            counters.remove(entries.get(i).getKey(), entries.get(i).getValue());
        }
    }

    private Duration longestWindow() {
        Duration longest = Duration.ZERO;
        for (AttemptProperties.Scope s : List.of(properties.login(), properties.recovery(), properties.claim())) {
            for (AttemptProperties.Limit l : List.of(s.pair(), s.subject(), s.ip())) {
                if (l.window().compareTo(longest) > 0) {
                    longest = l.window();
                }
            }
        }
        return longest;
    }

    private static boolean isLocked(Counter c, Instant now) {
        synchronized (c) {
            return c.lockedUntil != null && now.isBefore(c.lockedUntil);
        }
    }

    private static Instant windowStart(Counter c) {
        synchronized (c) {
            return c.windowStart;
        }
    }

    private static String key(Scope scope, Kind kind, Keys keys) {
        String value = switch (kind) {
            case PAIR -> normalize(keys.subject()) + "\u0000" + normalize(keys.pairWith());
            case SUBJECT -> normalize(keys.subject());
            case IP -> keys.ip() == null ? "" : keys.ip();
        };
        return scope.name() + "|" + kind.name() + "|" + value;
    }

    /**
     * 비교 키: 이름 비교 키와 같은 규칙(NFC·보이지 않는 글자·전각 + 앞뒤 공백 제거 + 소문자), {@value #MAX_KEY_CHARS}자까지. 아주 긴 입력은
     * 정규화 전에 먼저 자른다(로그인 아이디는 형식 검사 없이 들어온다 — 긴 값으로 정규화 CPU 를 쓰지 못하게).
     */
    static String normalize(String value) {
        if (value != null && value.length() > MAX_KEY_CHARS * 4) {
            value = value.substring(0, MAX_KEY_CHARS * 4);
        }
        String s = TextNormalizer.nameKey(value);
        return s.length() > MAX_KEY_CHARS ? s.substring(0, MAX_KEY_CHARS) : s;
    }
}
