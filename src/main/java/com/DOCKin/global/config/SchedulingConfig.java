package com.DOCKin.global.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

/**
 * {@code @Scheduled} 전용 스레드 풀(#244).
 *
 * <p>이 빈이 없으면 {@code TaskScheduler}가 브로커의 {@code messageBrokerTaskScheduler} 하나뿐이라 배치가
 * WebSocket heartbeat와 같은 풀에서 돈다. 크기 4는 지금의 예약 작업 수다 — 한 작업은 자기 자신과 겹치지
 * 않으므로, 색인이 몇 시간을 잡아도 나머지가 밀리지 않는다. 작업을 더하면 같이 늘린다.
 */
@Configuration
public class SchedulingConfig {

    /** 이름이 {@code taskScheduler}여야 {@code @Scheduled}가 둘 중에서 이것을 고른다. */
    @Bean
    public ThreadPoolTaskScheduler taskScheduler() {
        ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(4);
        scheduler.setThreadNamePrefix("scheduled-");
        return scheduler;
    }
}
