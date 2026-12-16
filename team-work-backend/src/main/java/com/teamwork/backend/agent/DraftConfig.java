package com.teamwork.backend.agent;

import jakarta.servlet.MultipartConfigElement;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import java.util.concurrent.Executor;

@Configuration
class DraftConfig {
    @Bean MultipartConfigElement uploadLimits() {
        return new MultipartConfigElement("", 10L << 20, 11L << 20, 0);
    }

    @Bean ThreadPoolTaskExecutor draftPool() {
        var pool = new ThreadPoolTaskExecutor();
        pool.setCorePoolSize(2);
        pool.setMaxPoolSize(4);
        pool.setQueueCapacity(16);
        pool.setThreadNamePrefix("draft-");
        return pool;
    }

    @Bean Executor draftExecutor(ThreadPoolTaskExecutor draftPool) {
        return draftPool::execute;
    }
}
