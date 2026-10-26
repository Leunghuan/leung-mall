package com.leung.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import javax.annotation.PostConstruct;

/** 阶段二的时间均使用毫秒；开关只控制后台任务，不改变业务状态规则。 */
@Data
@Component
@ConfigurationProperties(prefix = "leung.order")
public class OrderPipelineProperties {
    /** Boot 2.3 没有 listener.auto-startup 属性，由监听器注解显式读取此开关。 */
    private boolean consumerEnabled = true;
    private boolean relayEnabled = true;
    private boolean releaseEnabled = true;
    private boolean reconcileEnabled = true;
    private String streamKey = "stream:order:created";
    private String streamGroup = "order-kafka-relay";
    private int batchSize = 50;
    private long relayPollMs = 500;
    private long claimIdleMs = 30000;
    private long retryMaxMs = 300000;
    private long repairAfterMs = 120000;
    private long rejectAfterMs = 600000;
    private long repairIntervalMs = 30000;
    private long kafkaConfirmTimeoutMs = 5000;

    @PostConstruct
    public void validate() {
        if (batchSize < 1 || batchSize > 1000 || relayPollMs < 100 || claimIdleMs < 1000
                || retryMaxMs < claimIdleMs || repairAfterMs < 0 || rejectAfterMs <= repairAfterMs
                || repairIntervalMs < 1000 || kafkaConfirmTimeoutMs < 1
                || rejectAfterMs >= 86400000L || streamKey == null || streamKey.trim().isEmpty()
                || streamGroup == null || streamGroup.trim().isEmpty()) {
            throw new IllegalArgumentException("leung.order 参数无效：检查批次、时间、Stream 和消费组配置");
        }
    }
}
