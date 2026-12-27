package com.zimdugo.locker.infrastructure.config;

import java.util.concurrent.Executor;
import java.util.concurrent.ThreadPoolExecutor;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableAsync;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

@Configuration
@EnableAsync
public class LockerSuggestIndexSyncConfig {

    @Bean(name = "lockerSuggestIndexSyncExecutor")
    public Executor lockerSuggestIndexSyncExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(1);
        executor.setMaxPoolSize(1);
        executor.setQueueCapacity(0);
        executor.setThreadNamePrefix("locker-index-sync-");
        return executor;
    }

    /** 대기 중인 작업이 하나 있으면 그 작업이 새 요청까지 읽으므로, 그 뒤에 들어온 실행 요청은 버려도 된다. */
    @Bean(name = "searchReindexExecutor")
    public Executor searchReindexExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(1);
        executor.setMaxPoolSize(1);
        executor.setQueueCapacity(1);
        executor.setRejectedExecutionHandler(new ThreadPoolExecutor.DiscardPolicy());
        executor.setThreadNamePrefix("search-reindex-");
        return executor;
    }
}
