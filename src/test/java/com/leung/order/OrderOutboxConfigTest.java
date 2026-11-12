package com.leung.order;

import com.leung.config.OrderOutboxProperties;
import com.leung.config.StockReleaseProperties;
import com.leung.config.OrderTimeoutConsumerProperties;
import com.leung.mq.RocketMqTimeoutConsumer;
import com.leung.service.OrderTimeoutHandler;
import com.leung.mq.RocketMqTimeoutPublisher;
import com.leung.service.OrderOutboxService;
import com.leung.service.RedisStockReleaseExecutor;
import com.leung.task.OrderOutboxRelay;
import com.leung.task.RedisStockReleaseTask;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.context.ConfigurationPropertiesAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.test.util.ReflectionTestUtils;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

class OrderOutboxConfigTest {
    private ApplicationContextRunner context() {
        return new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(ConfigurationPropertiesAutoConfiguration.class))
                .withUserConfiguration(OrderOutboxProperties.class, StockReleaseProperties.class, OrderTimeoutConsumerProperties.class,
                        RocketMqTimeoutPublisher.class, OrderOutboxRelay.class, RedisStockReleaseTask.class, RocketMqTimeoutConsumer.class)
                .withBean(OrderTimeoutHandler.class, () -> mock(OrderTimeoutHandler.class))
                .withBean(OrderOutboxService.class, () -> mock(OrderOutboxService.class))
                .withBean(RedisStockReleaseExecutor.class, () -> mock(RedisStockReleaseExecutor.class));
    }

    @Test void mqDisabledByDefaultAndReleaseEnabledForUnifiedClose() {
        context().run(ctx -> {
            assertNull(ctx.getStartupFailure());
            assertFalse(ctx.containsBean("rocketMqTimeoutPublisher"));
            assertFalse(ctx.containsBean("orderOutboxRelay"));
            assertNotNull(ctx.getBean(RedisStockReleaseTask.class));
            assertFalse(ctx.containsBean("rocketMqTimeoutConsumer"));
        });
        context().withPropertyValues("leung.outbox.enabled=true").run(ctx -> {
            assertNull(ctx.getStartupFailure());
            assertNotNull(ctx.getBean(OrderOutboxRelay.class));
            assertNull(ReflectionTestUtils.getField(ctx.getBean(RocketMqTimeoutPublisher.class), "producer"));
        });
    }

    @Test void stockReleaseCanBeEnabledWhileMqRemainsDisabled() {
        context().withPropertyValues("leung.stock-release.enabled=true", "leung.outbox.enabled=false").run(ctx -> {
            assertNull(ctx.getStartupFailure());
            assertNotNull(ctx.getBean(RedisStockReleaseTask.class));
            assertFalse(ctx.containsBean("rocketMqTimeoutPublisher"));
        });
    }

    @Test void timeoutConsumerIsIndependentAndDoesNotConnectOnConstruction() {
        context().withPropertyValues("leung.timeout-consumer.enabled=true", "leung.stock-release.enabled=false").run(ctx -> {
            assertNull(ctx.getStartupFailure());
            assertNotNull(ctx.getBean(RocketMqTimeoutConsumer.class));
            assertNull(ReflectionTestUtils.getField(ctx.getBean(RocketMqTimeoutConsumer.class), "consumer"));
            assertFalse(ctx.containsBean("rocketMqTimeoutPublisher"));
            assertFalse(ctx.containsBean("redisStockReleaseTask"));
        });
    }
}
