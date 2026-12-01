package com.spatialcam.server.device;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * 사용자 요구(2026-12-01): 엣지(기기)와 대시보드(사람) 보안 경로를 섞지 않는다 — 이 테스트는 그중 <b>직접 참조가 없음</b>만
 * 확인하는 보조 장치다(소스 텍스트 검사, 주석 제외). 간접 의존(다른 클래스를 거친 참조)은 잡지 못한다 — ArchUnit 같은 의존
 * 분석은 넣지 않았다. 실제 보장은 DeviceAuthGrpcTests 의 동작 교차 테스트 두 개다: REST 에 기기 헤더만 → 401, gRPC 에 유효한
 * 사용자 JWT 만 → UNAUTHENTICATED.
 * <ul>
 *   <li>device 패키지 코드에 사람 인증(auth 패키지·SecurityContext·Spring Security 신원 타입) 직접 참조가 없다.
 *       PasswordEncoder(알고리즘)만 쓴다.</li>
 *   <li>사람 쪽(auth 패키지, REST 컨트롤러) 코드에 device 패키지 직접 참조가 없다.</li>
 *   <li>DeviceContext 를 직접 읽는 클래스가 SecurityContext·CurrentUser·사용자 Jwt 를 직접 읽지 않는다.</li>
 * </ul>
 */
class SecurityPathSeparationTests {

    static final Path MAIN = Path.of("src/main/java/com/spatialcam/server");
    static Map<Path, String> sources;

    @BeforeAll
    static void read() throws IOException {
        try (Stream<Path> files = Files.walk(MAIN)) {
            sources = files.filter(p -> p.toString().endsWith(".java"))
                    .collect(Collectors.toMap(Function.identity(), SecurityPathSeparationTests::content));
        }
        assertThat(sources).as("main sources found").hasSizeGreaterThan(50);
    }

    @Test
    void devicePackageDoesNotTouchHumanIdentity() {
        assertThat(in("device"))
                .allSatisfy((path, src) -> assertThat(src).as(path.toString())
                        .doesNotContain("com.spatialcam.server.auth")
                        .doesNotContain("SecurityContext")
                        .doesNotContain("org.springframework.security.core")
                        .doesNotContain("org.springframework.security.oauth2"));
    }

    @Test
    void humanSideDoesNotTouchTheDevicePackage() {
        Map<Path, String> human = sources.entrySet().stream()
                .filter(e -> e.getKey().startsWith(MAIN.resolve("auth")) || e.getValue().contains("@RestController"))
                .collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));
        assertThat(human).isNotEmpty();
        assertThat(human).allSatisfy((path, src) -> assertThat(src).as(path.toString())
                .doesNotContain("com.spatialcam.server.device"));
    }

    /** 사람 신원을 읽는 표지: SecurityContext(Holder), CurrentUser, @AuthenticationPrincipal, Jwt 타입(단어 경계로). */
    static final Pattern HUMAN_IDENTITY =
            Pattern.compile("\\bSecurityContext\\w*\\b|\\bCurrentUser\\b|@AuthenticationPrincipal\\b|\\bJwt\\b");

    @Test
    void noClassReadsBothIdentities() {
        List<String> mixed = sources.entrySet().stream()
                .filter(e -> e.getValue().contains("DeviceContext") && HUMAN_IDENTITY.matcher(e.getValue()).find())
                .map(e -> e.getKey().toString()).toList();
        assertThat(mixed).isEmpty();
    }

    @Test
    void commentStripperKeepsStringLiteralsAndDropsComments() {
        String src = """
                String url = "http://example.com/a//b"; // trailing
                char c = '/'; /* block
                   comment */ String s = "/* not a comment */";
                String t = \"""
                    text // block
                    \""";
                """;
        String code = stripComments(src);

        assertThat(code).contains("\"http://example.com/a//b\"").contains("\"/* not a comment */\"")
                .contains("text // block").contains("'/'")
                .doesNotContain("trailing").doesNotContain("/* block").doesNotContain("comment */ String");
        assertThat(HUMAN_IDENTITY.matcher("Jwt jwt").find()).isTrue();
        assertThat(HUMAN_IDENTITY.matcher("JwtDecoder decoder").find()).isFalse();   // 다른 이름은 걸리지 않는다
    }

    private static Map<Path, String> in(String pkg) {
        Map<Path, String> m = sources.entrySet().stream().filter(e -> e.getKey().startsWith(MAIN.resolve(pkg)))
                .collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));
        assertThat(m).as(pkg).isNotEmpty();
        return m;
    }

    /** 주석을 뺀 코드 — javadoc 이 "SecurityContext 에 넣지 않는다" 처럼 설명하는 것은 의존이 아니다. */
    private static String content(Path p) {
        try {
            return stripComments(Files.readString(p, StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** 주석만 지운다. 문자열·문자·텍스트 블록 리터럴 안의 {@code //}·{@code /*} 는 그대로 둔다(작은 상태 기계). */
    static String stripComments(String src) {
        StringBuilder out = new StringBuilder(src.length());
        int i = 0;
        int n = src.length();
        while (i < n) {
            char c = src.charAt(i);
            if (src.startsWith("\"\"\"", i)) {                       // 텍스트 블록
                int end = src.indexOf("\"\"\"", i + 3);
                end = end < 0 ? n : end + 3;
                out.append(src, i, end);
                i = end;
            } else if (c == '"' || c == '\'') {                        // 문자열·문자 리터럴(이스케이프 포함)
                int j = i + 1;
                while (j < n && src.charAt(j) != c && src.charAt(j) != '\n') {
                    j += src.charAt(j) == '\\' ? 2 : 1;
                }
                j = Math.min(j + 1, n);
                out.append(src, i, j);
                i = j;
            } else if (src.startsWith("//", i)) {
                int end = src.indexOf('\n', i);
                i = end < 0 ? n : end;
            } else if (src.startsWith("/*", i)) {
                int end = src.indexOf("*/", i + 2);
                i = end < 0 ? n : end + 2;
            } else {
                out.append(c);
                i++;
            }
        }
        return out.toString();
    }
}
