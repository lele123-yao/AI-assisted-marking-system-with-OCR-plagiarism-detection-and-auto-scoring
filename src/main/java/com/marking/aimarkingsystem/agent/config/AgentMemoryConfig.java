package com.marking.aimarkingsystem.agent.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

/**
 * 长期记忆归档线程池。
 *
 * 为什么独立线程池：切片 + embedding + 摘要都要调外部模型，耗时不可控，
 * 绝不能阻塞对话主链路；同时池子要小（core 1 / max 2），避免并发归档把 embedding 额度打满。
 */
@Configuration
public class AgentMemoryConfig {

    @Bean(name = "agentMemoryExecutor")
    public ThreadPoolTaskExecutor agentMemoryExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(1);
        executor.setMaxPoolSize(2);
        executor.setQueueCapacity(200);
        executor.setThreadNamePrefix("agent-memory-");
        executor.setWaitForTasksToCompleteOnShutdown(true);
        executor.setAwaitTerminationSeconds(30);
        executor.initialize();
        return executor;
    }
}
