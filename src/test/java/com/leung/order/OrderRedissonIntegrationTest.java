package com.leung.order;

import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

/** 复用全部 Redis 场景，额外覆盖 Spring Boot 实际选择的 Redisson 连接工厂。 */
@EnabledIfEnvironmentVariable(named = "STAGE2_REDIS_PORT", matches = ".+")
class OrderRedissonIntegrationTest extends OrderRedisIntegrationTest {
    @Override boolean useRedisson() { return true; }
}
