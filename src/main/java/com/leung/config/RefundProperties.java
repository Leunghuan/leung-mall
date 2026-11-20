package com.leung.config;
import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;
import javax.annotation.PostConstruct;

/** 退款任务独立开关，只有模拟渠道启用时才装配处理器。 */
@Data
@Component
@ConfigurationProperties(prefix="leung.refund")
public class RefundProperties {
    private boolean enabled=true;
    private long pollMs=1000;
    private int batchSize=20;
    private int leaseSeconds=60;
    private int maxAttempts=10;
    private int retryInitialSeconds=2;
    private int retryMaxSeconds=300;
    @PostConstruct public void validate() {
        if(pollMs<100 || batchSize<1 || batchSize>500 || leaseSeconds<10 || leaseSeconds>3600
                || maxAttempts<1 || maxAttempts>100 || retryInitialSeconds<1 || retryMaxSeconds<retryInitialSeconds || retryMaxSeconds>86400)
            throw new IllegalArgumentException("leung.refund配置无效");
    }
}
