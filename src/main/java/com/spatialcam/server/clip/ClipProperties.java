package com.spatialcam.server.clip;

import java.nio.file.Path;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.util.unit.DataSize;

/**
 * 클립 수신 설정 ({@code spatialcam.clip.*}).
 *
 * @param maxSize    클립 1개 상한. 넘는 total_bytes 는 INVALID_ARGUMENT
 * @param stagingDir 수신 중 클립을 쓰는 임시 디렉터리
 */
@ConfigurationProperties("spatialcam.clip")
public record ClipProperties(
        @DefaultValue("512MB") DataSize maxSize,
        Path stagingDir) {
}