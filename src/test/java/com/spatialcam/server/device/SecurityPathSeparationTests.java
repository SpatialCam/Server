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
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * 사용자 요구(2026-12-01): 엣지(기기)와 대시보드(사람) 보안 경로를 섞지 않는다 — 구조로 고정한다.
 * <ul>
 *   <li>기기 신원은 gRPC Context({@link DeviceContext})에만, 사람 신원은 Spring Security(SecurityContext·JWT)에만 있다.</li>
 *   <li>device 패키지는 사람 인증(auth 패키지·Spring Security 의 신원 타입)을 참조하지 않는다. PasswordEncoder(알고리즘)만 쓴다.</li>
 *   <li>사람 쪽(auth 패키지, REST 컨트롤러)은 device 패키지를 참조하지 않는다.</li>
 *   <li>어떤 클래스도 두 신원을 함께 읽지 않는다 — DeviceContext 를 읽는 곳에서 SecurityContext·CurrentUser 를 읽지 않는다.</li>
 * </ul>
 * 동작 교차 테스트(REST 에 기기 헤더 → 401, gRPC 에 사람 JWT → UNAUTHENTICATED)는 DeviceAuthGrpcTests.
 * 소스 텍스트 검사라 단순하지만, 의존이 새로 생기면 바로 드러난다.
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

    @Test
    void noClassReadsBothIdentities() {
        List<String> mixed = sources.entrySet().stream()
                .filter(e -> e.getValue().contains("DeviceContext")
                        && (e.getValue().contains("SecurityContext") || e.getValue().contains("CurrentUser")
                        || e.getValue().contains("@AuthenticationPrincipal") || e.getValue().contains("Jwt ")))
                .map(e -> e.getKey().toString()).toList();
        assertThat(mixed).isEmpty();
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
            String src = Files.readString(p, StandardCharsets.UTF_8);
            return src.replaceAll("(?s)/\\*.*?\\*/", "").replaceAll("//[^\\n]*", "");
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
