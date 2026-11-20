package com.leung.config;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;

/** 即使误设开关，也不能在非开发/演示环境启用直接支付成功的接口。 */
@Configuration
@ConditionalOnProperty(name = "leung.payment.mock-enabled", havingValue = "true")
public class MockPaymentConfig {
    public MockPaymentConfig(Environment environment) {
        if (!environment.acceptsProfiles(Profiles.of("dev", "demo"))) {
            throw new IllegalStateException("模拟支付只能在dev/demo环境显式启用");
        }
    }
}
