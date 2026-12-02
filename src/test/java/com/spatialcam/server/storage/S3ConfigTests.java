package com.spatialcam.server.storage;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.URI;
import java.net.URL;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.BindException;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;
import org.springframework.boot.env.PropertiesPropertySourceLoader;
import org.springframework.core.env.MutablePropertySources;
import org.springframework.core.env.PropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;
import org.springframework.core.io.ClassPathResource;

import software.amazon.awssdk.auth.credentials.AwsCredentialsProvider;
import software.amazon.awssdk.auth.credentials.AwsSessionCredentials;
import software.amazon.awssdk.auth.credentials.DefaultCredentialsProvider;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;

/**
 * 스토리지 모드·자격 증명 선택(로컬 MinIO / AWS S3). AWS 실제 접속은 하지 않는다(IMDS 없음) — EC2 시스템 테스트에서.
 * MinIO 경로 회귀는 S3ObjectStorageTests 등 Testcontainers 시험이 본다.
 */
class S3ConfigTests {

    private static final URI MINIO = URI.create("http://localhost:9000");

    private static S3Properties props(URI endpoint, String region, String accessKey, String secretKey, URI publicEndpoint,
                                      Boolean pathStyle) {
        return new S3Properties(endpoint, region, accessKey, secretKey, "clips-bucket", Duration.ofSeconds(8),
                publicEndpoint, Duration.ofMinutes(10), pathStyle);
    }

    private static S3Properties bind(Map<String, String> values) {
        Map<String, String> source = new HashMap<>();
        values.forEach((k, v) -> source.put("spatialcam.s3." + k, v));
        return new Binder(new MapConfigurationPropertySource(source)).bind("spatialcam.s3", S3Properties.class).get();
    }

    @Test
    void anEndpointWithBothKeysUsesThemWithPathStyle() {
        S3Properties p = props(MINIO, "us-east-1", "dev-access", "dev-secret-key", null, null);

        AwsCredentialsProvider credentials = S3Config.credentials(p);
        assertThat(credentials).isInstanceOf(StaticCredentialsProvider.class);
        assertThat(credentials.resolveCredentials().accessKeyId()).isEqualTo("dev-access");
        assertThat(p.usesPathStyle()).isTrue();
        assertThat(S3Config.browserOrigin(p)).isEqualTo(MINIO);
    }

    @Test
    void anEmptyEndpointIsAwsWithTheInstanceRoleAndTheBucketHost() {
        S3Properties p = props(null, "ap-northeast-2", null, null, null, null);

        AwsCredentialsProvider credentials = S3Config.credentials(p);
        try {
            assertThat(credentials).isInstanceOf(DefaultCredentialsProvider.class);
        } finally {
            ((DefaultCredentialsProvider) credentials).close();
        }
        assertThat(p.awsRegionalEndpoint()).isTrue();
        assertThat(p.usesPathStyle()).isFalse();
        assertThat(p.effectivePublicEndpoint()).isNull();
        // CSP 출처 = 서명 링크의 호스트(가상 호스트 방식)
        assertThat(S3Config.browserOrigin(p)).isEqualTo(URI.create("https://clips-bucket.s3.ap-northeast-2.amazonaws.com"));
    }

    @Test
    void awsPresignedLinksUseTheBucketHostAndCarryTheSessionToken() {
        S3Properties p = props(null, "ap-northeast-2", null, null, null, null);
        // 인스턴스 역할 = 임시 자격 증명(세션 토큰 포함). 여기서는 같은 모양의 고정 값으로 서명만 본다
        AwsCredentialsProvider role = StaticCredentialsProvider.create(
                AwsSessionCredentials.create("ASIATESTKEY", "test-secret", "test-session-token"));

        try (S3Presigner presigner = new S3Config().s3Presigner(p, role)) {
            URL url = presigner.presignGetObject(r -> r.signatureDuration(p.downloadUrlTtl())
                    .getObjectRequest(g -> g.bucket(p.bucket()).key("clips/a.mp4"))).url();

            assertThat(url.getHost()).isEqualTo("clips-bucket.s3.ap-northeast-2.amazonaws.com");
            assertThat(url.getPath()).isEqualTo("/clips/a.mp4");
            assertThat(url.getQuery()).contains("X-Amz-Security-Token=").contains("X-Amz-Expires=600")
                    .contains("X-Amz-Credential=ASIATESTKEY%2F").contains("%2Fap-northeast-2%2Fs3%2Faws4_request");   // 서명 리전
        }
    }

    @Test
    void theMinioPresignerSignsForThePublicEndpoint() {
        URI phone = URI.create("http://192.168.0.10:9000");
        S3Properties p = props(MINIO, "us-east-1", "dev-access", "dev-secret-key", phone, null);

        try (S3Presigner presigner = new S3Config().s3Presigner(p, S3Config.credentials(p))) {
            URL url = presigner.presignGetObject(r -> r.signatureDuration(p.downloadUrlTtl())
                    .getObjectRequest(g -> g.bucket(p.bucket()).key("clips/a.mp4"))).url();

            assertThat(url.getHost() + ":" + url.getPort()).isEqualTo("192.168.0.10:9000");
            assertThat(url.getPath()).isEqualTo("/clips-bucket/clips/a.mp4");   // path-style
            assertThat(url.getQuery()).doesNotContain("X-Amz-Security-Token");
        }
        assertThat(S3Config.browserOrigin(p)).isEqualTo(phone);
    }

    @Test
    void awsModeRequiresTheRegion() {
        // 빠지면 다른 리전 호스트로 서명돼 요청(301)·링크·CSP 가 모두 틀린다 — 기본값으로 메우지 않는다
        assertThatThrownBy(() -> props(null, null, null, null, null, null))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("S3_REGION");
        assertThatThrownBy(() -> props(null, " ", null, null, null, null)).isInstanceOf(IllegalArgumentException.class);
        assertThat(props(MINIO, null, "dev-access", "dev-secret-key", null, null).region()).isEqualTo("us-east-1");
    }

    @Test
    void toStringHidesTheSecretKey() {
        assertThat(props(MINIO, "us-east-1", "dev-access", "dev-secret-key", null, null).toString())
                .contains("dev-access").contains("secretKey=***").doesNotContain("dev-secret-key");
    }

    @Test
    void onlyOneKeyFailsFast() {
        assertThatThrownBy(() -> props(MINIO, "us-east-1", "dev-access", null, null, null))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("together");
        assertThatThrownBy(() -> props(MINIO, "us-east-1", " ", "dev-secret-key", null, null))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("together");
    }

    @Test
    void staticKeysWithTheAwsEndpointFailFast() {
        // 운영에 로컬 MinIO 기본 키가 그대로 들어간 경우 — 이름 비교가 아니라 "AWS 에서는 정적 키 없음" 규칙으로 막는다
        assertThatThrownBy(() -> props(null, "ap-northeast-2", "spatialcam", "spatialcam-secret", null, null))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("instance role")
                .hasMessageNotContaining("spatialcam-secret");
    }

    @Test
    void anEndpointWithoutKeysUsesTheDefaultChainAndPathStyleCanBeOverridden() {
        S3Properties p = props(MINIO, "us-east-1", null, null, null, false);

        AwsCredentialsProvider credentials = S3Config.credentials(p);
        try {
            assertThat(credentials).isInstanceOf(DefaultCredentialsProvider.class);
        } finally {
            ((DefaultCredentialsProvider) credentials).close();
        }
        assertThat(p.usesPathStyle()).isFalse();
    }

    @Test
    void emptyEnvironmentValuesBindAsAbsent() throws Exception {
        // 운영 .env: S3_ENDPOINT= · S3_ACCESS_KEY= · S3_SECRET_KEY= — 빈 환경 변수는 application.properties 의 ${VAR:기본값} 을 덮는다
        // (기본값으로 떨어지지 않는다). 실제 properties 파일 + 시스템 환경 변수 소스로 바인딩까지 확인
        S3Properties aws = bindApplicationProperties(Map.of("S3_ENDPOINT", "", "S3_ACCESS_KEY", "", "S3_SECRET_KEY", "",
                "S3_REGION", "ap-northeast-2", "S3_BUCKET", "clips-bucket"));
        assertThat(aws.awsRegionalEndpoint()).isTrue();
        assertThat(aws.staticCredentials()).isFalse();
        assertThat(aws.pathStyle()).isNull();
        assertThat(aws.usesPathStyle()).isFalse();
        assertThat(aws.region()).isEqualTo("ap-northeast-2");

        // 키를 빼먹음(변수 자체가 없음) → MinIO 개발 키가 기본값으로 들어와 기동 실패 — 의도된 안전장치
        assertThatThrownBy(() -> bindApplicationProperties(Map.of("S3_ENDPOINT", "", "S3_REGION", "ap-northeast-2")))
                .isInstanceOf(BindException.class).hasRootCauseInstanceOf(IllegalArgumentException.class);
        // 리전을 빼먹음 → 기동 실패(us-east-1 로 떨어지지 않는다)
        assertThatThrownBy(() -> bindApplicationProperties(Map.of("S3_ENDPOINT", "", "S3_ACCESS_KEY", "", "S3_SECRET_KEY", "")))
                .isInstanceOf(BindException.class).rootCause().hasMessageContaining("S3_REGION");

        // 아무것도 안 줌 = 로컬 개발: MinIO + 정적 키 + path-style + us-east-1
        S3Properties dev = bindApplicationProperties(Map.of());
        assertThat(dev.endpoint()).isEqualTo(MINIO);
        assertThat(dev.staticCredentials()).isTrue();
        assertThat(dev.usesPathStyle()).isTrue();
        assertThat(dev.region()).isEqualTo("us-east-1");
    }

    @Test
    void mapBindingRulesMatchTheRecord() {
        S3Properties aws = bind(Map.of("endpoint", "", "access-key", "", "secret-key", "", "path-style", "",
                "region", "ap-northeast-2"));
        assertThat(aws.awsRegionalEndpoint()).isTrue();
        assertThat(bind(Map.of("endpoint", "http://minio:9000", "access-key", "a", "secret-key", "b", "path-style", "false"))
                .usesPathStyle()).isFalse();
    }

    /** application.properties + 주어진 환경 변수(시스템 환경 변수 소스 — 실제 기동과 같은 해석 규칙)로 spatialcam.s3 를 바인딩. */
    private static S3Properties bindApplicationProperties(Map<String, Object> env) throws java.io.IOException {
        StandardEnvironment environment = new StandardEnvironment();
        MutablePropertySources sources = environment.getPropertySources();
        sources.remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);   // 이 JVM 의 실제 S3_* 가 섞이지 않게
        sources.remove(StandardEnvironment.SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME);
        sources.addFirst(new SystemEnvironmentPropertySource("test-env", env));
        for (PropertySource<?> ps : new PropertiesPropertySourceLoader()
                .load("application", new ClassPathResource("application.properties"))) {
            sources.addLast(ps);
        }
        return Binder.get(environment).bind("spatialcam.s3", S3Properties.class).get();
    }
}
