package com.leung.order;

import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

/** 与实际应用Redisson连接工厂保持一致，复用所有库存归还Lua和恢复场景。 */
@EnabledIfEnvironmentVariable(named = "STAGE2_REDIS_PORT", matches = ".+")
class StockReleaseRedissonIntegrationTest extends StockReleaseRedisIntegrationTest {
    @Override boolean useRedisson() { return true; }
}
