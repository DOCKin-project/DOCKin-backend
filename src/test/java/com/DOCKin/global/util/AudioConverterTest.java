package com.DOCKin.global.util;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.MockMultipartFile;

import java.io.File;
import java.net.URISyntaxException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AudioConverterTest {

    @TempDir
    Path dir;

    private AudioConverter converter(String mode, Duration timeout) throws URISyntaxException {
        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        String classes = Path.of(FakeFfmpeg.class.getProtectionDomain().getCodeSource().getLocation().toURI()).toString();
        return new AudioConverter(List.of(java, "-cp", classes, FakeFfmpeg.class.getName(), mode), timeout, dir);
    }

    private static MockMultipartFile audio() {
        return new MockMultipartFile("file", "a.m4a", "audio/mp4", new byte[]{1, 2, 3});
    }

    @Test
    @DisplayName("변환에 성공하면 결과 파일만 남고 입력 파일은 지워진다")
    void 성공() throws Exception {
        File wav = converter("ok", Duration.ofSeconds(20)).convertToWav(audio());

        assertThat(dir.toFile().listFiles()).containsExactly(wav);
    }

    @Test
    @DisplayName("ffmpeg가 실패하면 예외를 던지고 임시 파일을 남기지 않는다")
    void 실패() throws Exception {
        AudioConverter converter = converter("fail", Duration.ofSeconds(20));

        assertThatThrownBy(() -> converter.convertToWav(audio())).hasMessageContaining("Exit Code: 1");

        assertThat(dir.toFile().listFiles()).isEmpty();
    }

    @Test
    @DisplayName("ffmpeg가 제한 시간 안에 안 끝나면 죽이고 예외를 던지며 임시 파일을 남기지 않는다")
    void 시간_초과() throws Exception {
        AudioConverter converter = converter("hang", Duration.ofSeconds(2));
        long started = System.nanoTime();

        assertThatThrownBy(() -> converter.convertToWav(audio())).hasMessageContaining("시간 제한");

        assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(15));
        assertThat(dir.toFile().listFiles()).isEmpty();
    }
}
