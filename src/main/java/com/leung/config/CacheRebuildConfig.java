package com.leung.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

/**
 * 逻辑过期异步重建用的线程池。
 *
 * <p>单独一个池，不占 ForkJoinPool.commonPool（那边会被并行流共用，重建任务可能被饿死）。
 * 队列满时用默认的 AbortPolicy 抛异常，由调用方捕获后复位重建标志——
 * 不能用 DiscardPolicy：任务被静默丢弃时标志不会复位，重建会被永久关掉。
 */
@Configuration
public class CacheRebuildConfig {

    @Bean("cacheRebuildExecutor")
    public ThreadPoolTaskExecutor cacheRebuildExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(1);
        executor.setMaxPoolSize(2);
        executor.setQueueCapacity(200);
        executor.setThreadNamePrefix("cache-rebuild-");
        executor.setWaitForTasksToCompleteOnShutdown(true);
        executor.setAwaitTerminationSeconds(5);
        executor.initialize();
        return executor;
    }
}
