package com.leung.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import javax.annotation.PostConstruct;

/** Outbox投递配置及MQ连接参数；投递和消费使用独立开关，均默认关闭。 */
@Data
@Component
@ConfigurationProperties(prefix = "leung.outbox")
public class OrderOutboxProperties {
    private boolean enabled = false;
    /** 连接Proxy gRPC端口，不是NameServer或Broker管理端口。 */
    private String endpoints = "192.168.30.100:8088";
    private String topic = "order-timeout-check";
    /** 私人虚拟机实验尚未配置TLS，后续部署按实际证书配置。 */
    private boolean sslEnabled = false;
    private long requestTimeoutMs = 5000;
    private long pollMs = 1000;
    private int batchSize = 20;
    /** 一次只领取一条再发送，避免后面的任务尚未发送租约就先过期。 */
    private int leaseSeconds = 60;
    private int maxAttempts = 10;
    private int retryInitialSeconds = 2;
    private int retryMaxSeconds = 300;

    @PostConstruct
    public void validate() {
        if (endpoints == null || endpoints.trim().isEmpty() || topic == null || topic.trim().isEmpty()
                || requestTimeoutMs < 100 || requestTimeoutMs > 30000 || pollMs < 100
                || batchSize < 1 || batchSize > 500 || leaseSeconds < 10 || leaseSeconds > 3600
                || leaseSeconds * 1000L < requestTimeoutMs * 4 || maxAttempts < 1 || maxAttempts > 100
                || retryInitialSeconds < 1 || retryMaxSeconds < retryInitialSeconds || retryMaxSeconds > 86400) {
            throw new IllegalArgumentException("leung.outbox配置无效，请检查租约、发送超时、重试和Topic");
        }
    }
}
