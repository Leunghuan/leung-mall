package com.leung.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;
import javax.annotation.PostConstruct;

/** 到期检查消费独立开关；连接地址和Topic复用Outbox配置，不等于自动开启投递。 */
@Data
@Component
@ConfigurationProperties(prefix = "leung.timeout-consumer")
public class OrderTimeoutConsumerProperties {
    private boolean enabled = false;
    private String group = "order-timeout-check-group";
    private int awaitSeconds = 5;
    private int invisibleSeconds = 30;
    /** 仅空拉取和接收异常退避，有消息时不等待。 */
    private long pollMs = 1000;
    private int batchSize = 8;
    private int workerThreads = 4;
    private int shutdownSeconds = 35;

    @PostConstruct
    public void validate() {
        if (group == null || group.trim().isEmpty() || awaitSeconds < 1 || awaitSeconds > 20
                || invisibleSeconds < 10 || invisibleSeconds > 3600 || pollMs < 100 || pollMs > 60000
                || batchSize < 1 || batchSize > 32 || workerThreads < 1 || workerThreads > batchSize
                || shutdownSeconds < 1 || shutdownSeconds > 120) {
            throw new IllegalArgumentException("到期消费者配置无效");
        }
    }
}
