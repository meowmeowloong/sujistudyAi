package com.sujistudy.a2a;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledThreadPoolExecutor;

@Configuration
class A2aConfig {

    @Bean(destroyMethod = "shutdownNow")
    ExecutorService a2aExecutor() {
        return Executors.newFixedThreadPool(2, work -> new Thread(work, "a2a-worker"));
    }

    @Bean(destroyMethod = "shutdownNow")
    ScheduledExecutorService a2aTimeouts() {
        var scheduler = new ScheduledThreadPoolExecutor(1, work -> new Thread(work, "a2a-timeout"));
        scheduler.setRemoveOnCancelPolicy(true);
        return scheduler;
    }
}
