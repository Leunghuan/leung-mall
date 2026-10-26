package com.leung.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import java.time.Clock;
import java.time.ZoneId;

@Configuration
public class OrderPipelineConfig {
    /** 统一使用 Unix 时间计算预占年龄，测试中可替换时钟复现临界竞争。 */
    @Bean
    public Clock orderClock() {
        // millis 仍是 Unix 时间；订单的 LocalDateTime 必须延续项目的上海时区。
        return Clock.system(ZoneId.of("Asia/Shanghai"));
    }
}
