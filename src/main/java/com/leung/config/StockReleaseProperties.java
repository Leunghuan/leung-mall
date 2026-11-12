package com.leung.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;
import javax.annotation.PostConstruct;

/** Redis归还处理器独立开关；租约、批次和退避策略复用leung.outbox配置。 */
@Data
@Component
@ConfigurationProperties(prefix = "leung.stock-release")
public class StockReleaseProperties {
    // 所有关单入口改为持久归还后，默认必须有人处理待办；故障演练仍可显式关闭。
    private boolean enabled = true;
    private long pollMs = 1000;

    @PostConstruct
    public void validate() {
        if (pollMs < 100 || pollMs > 60000) throw new IllegalArgumentException("库存归还轮询间隔无效");
    }
}
