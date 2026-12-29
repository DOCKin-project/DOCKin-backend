package com.DOCKin.global.config;

import com.DOCKin.global.testsupport.ContainerTestSupport;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.scheduling.annotation.Scheduled;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/** {@code @Scheduled} 작업이 WebSocket heartbeat 스레드에서 돌지 않는지 본다(#244). */
@SpringBootTest
class SchedulerPoolTest extends ContainerTestSupport {

    static class Probe {
        final CompletableFuture<String> thread = new CompletableFuture<>();

        @Scheduled(fixedDelay = 60_000)
        public void run() {
            thread.complete(Thread.currentThread().getName());
        }
    }

    @TestConfiguration
    static class ProbeConfig {
        @Bean
        Probe probe() {
            return new Probe();
        }
    }

    @Autowired
    Probe probe;

    @Test
    @DisplayName("@Scheduled 작업은 heartbeat 스레드(MessageBroker-*)가 아니라 전용 풀에서 돈다")
    void 전용_풀() throws Exception {
        assertThat(probe.thread.get(10, TimeUnit.SECONDS)).startsWith("scheduled-");
    }
}
