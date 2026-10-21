package com.leung.auth;

import cn.dev33.satoken.SaManager;
import cn.dev33.satoken.dao.SaTokenDaoForRedisTemplate;
import cn.dev33.satoken.spring.SaBeanInject;
import cn.dev33.satoken.spring.SaBeanRegister;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.context.ConfigurationPropertiesAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.data.redis.connection.RedisConnectionFactory;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class SaTokenRedisWiringTest {
    @Test void boot23RegistersRedisBackedSaTokenDaoAndConfiguration() throws Exception {
        try (SaTestContext isolation = new SaTestContext(mock(RbacRepository.class))) {
            RedisConnectionFactory connectionFactory = mock(RedisConnectionFactory.class);
            new ApplicationContextRunner()
                    .withConfiguration(AutoConfigurations.of(ConfigurationPropertiesAutoConfiguration.class,
                            SaBeanRegister.class, SaBeanInject.class,
                            SaTokenDaoForRedisTemplate.class))
                    .withBean(RedisConnectionFactory.class, () -> connectionFactory)
                    .withPropertyValues("sa-token.token-name=authorization", "sa-token.timeout=86400",
                            "sa-token.active-timeout=1800", "sa-token.is-read-cookie=false", "sa-token.is-print=false")
                    .run(context -> {
                        assertNull(context.getStartupFailure());
                        SaTokenDaoForRedisTemplate dao = context.getBean(SaTokenDaoForRedisTemplate.class);
                        assertTrue(dao.isInit);
                        assertSame(connectionFactory, dao.stringRedisTemplate.getConnectionFactory());
                        assertSame(dao, SaManager.getSaTokenDao());
                        assertEquals("authorization", SaManager.getConfig().getTokenName());
                        assertEquals(86400, SaManager.getConfig().getTimeout());
                        assertEquals(1800, SaManager.getConfig().getActiveTimeout());
                    });
        }
    }
}
