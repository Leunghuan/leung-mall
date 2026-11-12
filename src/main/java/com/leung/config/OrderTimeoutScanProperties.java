package com.leung.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;
import javax.annotation.PostConstruct;

/** 只配置超时兜底扫描，不改变阶段二对账任务的频率。 */
@Data
@Component
@ConfigurationProperties(prefix = "leung.task")
public class OrderTimeoutScanProperties {
    private long timeoutScanDelayMs = 300000;
    private int timeoutScanBatchSize = 500;

    @PostConstruct
    public void validate() {
        if (timeoutScanDelayMs < 1000 || timeoutScanDelayMs > 86400000
                || timeoutScanBatchSize < 1 || timeoutScanBatchSize > 500) {
            throw new IllegalArgumentException("超时扫描间隔或批次配置无效");
        }
    }
}
