package com.DOCKin.global.util;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.multipart.MultipartFile;

import java.io.*;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

@Component
@Slf4j
public class AudioConverter {
    private final List<String> ffmpeg;
    private final Duration timeout;
    private final Path tempDir;

    @Autowired
    public AudioConverter(@Value("${ffmpeg.timeout-seconds:60}") long timeoutSeconds) {
        this(List.of("ffmpeg"), Duration.ofSeconds(timeoutSeconds), Path.of(System.getProperty("java.io.tmpdir")));
    }

    AudioConverter(List<String> ffmpeg, Duration timeout, Path tempDir) {
        this.ffmpeg = ffmpeg;
        this.timeout = timeout;
        this.tempDir = tempDir;
    }

    /** 성공하면 돌려준 파일은 부른 쪽이 지운다. 실패하면 임시 파일을 남기지 않는다(#233). */
    public File convertToWav(MultipartFile multipartFile) throws IOException, InterruptedException {
        File tempInput = null;
        File tempOutput = null;
        boolean converted = false;
        try {
            //임시 파일 생성
            tempInput = File.createTempFile("stt_input_", "_" + multipartFile.getOriginalFilename(), tempDir.toFile());
            multipartFile.transferTo(tempInput);

            // 결과 파일 경로 설정
            tempOutput = File.createTempFile("stt_output_", ".wav", tempDir.toFile());

            //FFmpeg 명령어 실행
            List<String> command = new ArrayList<>(ffmpeg);
            command.addAll(List.of(
                    "-y",
                    "-i", tempInput.getAbsolutePath(),
                    "-acodec", "pcm_s16le",
                    "-ar", "16000",
                    "-ac", "1",
                    tempOutput.getAbsolutePath()
            ));

            // 출력은 다른 스레드가 읽는다. 여기서 읽으면 멎은 ffmpeg 앞에서 시간 제한까지 가지 못한다.
            ProcessBuilder pb = new ProcessBuilder(command);
            pb.redirectErrorStream(true);
            Process process = pb.start();
            Thread reader = drain(process);

            try {
                if (!process.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS)) {
                    throw new RuntimeException("FFmpeg 변환이 시간 제한을 넘었습니다. timeout=" + timeout);
                }
            } finally {
                if (process.isAlive()) {
                    // 죽을 때까지 기다려야 그 프로세스가 쥔 파일을 지울 수 있다.
                    process.destroyForcibly().waitFor(5, TimeUnit.SECONDS);
                }
            }

            reader.join(1000);
            if (process.exitValue() != 0) {
                throw new RuntimeException("FFmpeg 변환 실패. Exit Code: " + process.exitValue());
            }
            converted = true;
            return tempOutput;
        } finally {
            delete(tempInput);
            if (!converted) {
                delete(tempOutput);
            }
        }
    }

    private static Thread drain(Process process) {
        Thread reader = new Thread(() -> {
            try (BufferedReader output = new BufferedReader(new InputStreamReader(process.getInputStream()))) {
                String line;
                while ((line = output.readLine()) != null) {
                    log.debug("FFmpeg Log: {}", line);
                }
            } catch (IOException e) {
                log.debug("FFmpeg 출력을 더 읽지 못했습니다. cause={}", e.toString());
            }
        }, "ffmpeg-output");
        reader.setDaemon(true);
        reader.start();
        return reader;
    }

    private static void delete(File file) {
        if (file != null && file.exists() && !file.delete()) {
            log.warn("임시 파일을 지우지 못했습니다. path={}", file);
        }
    }
}
