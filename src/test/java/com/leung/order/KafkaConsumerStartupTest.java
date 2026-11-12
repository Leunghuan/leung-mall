package com.leung.order;

import com.leung.mapper.MqDeadLetterMapper;
import com.leung.mq.*;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.MapPropertySource;
import org.springframework.kafka.annotation.EnableKafka;
import org.springframework.kafka.config.ConcurrentKafkaListenerContainerFactory;
import org.springframework.kafka.config.KafkaListenerEndpointRegistry;
import org.springframework.kafka.core.ConsumerFactory;
import org.springframework.kafka.listener.MessageListenerContainer;

import java.util.Collections;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

class KafkaConsumerStartupTest {
    @Test void explicitSwitchStopsAllRealListenerContainersBeforeConnectingToBroker() {
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("acceptance",
                    Collections.singletonMap("leung.order.consumer-enabled", false)));
            context.register(KafkaConfiguration.class);
            // 依赖使用已构造的桩对象，避免 Spring 再次处理 mock 类继承的 @Resource 字段。
            context.getBeanFactory().registerSingleton("orderMessageHandler", mock(OrderMessageHandler.class));
            context.getBeanFactory().registerSingleton("deadLetterMapper", mock(MqDeadLetterMapper.class));
            context.getBeanFactory().registerSingleton("meterRegistry", new SimpleMeterRegistry());
            context.register(OrderCreatedConsumer.class, OrderRetryConsumer.class,
                    OrderDlqConsumer.class);
            context.refresh();
            KafkaListenerEndpointRegistry registry = context.getBean(KafkaListenerEndpointRegistry.class);
            assertEquals(3, registry.getListenerContainers().size());
            for (MessageListenerContainer container : registry.getListenerContainers()) {
                // 验证真实注解解析和容器启动行为，避免使用当前 Boot 版本不支持的属性而静默失效。
                assertFalse(container.isAutoStartup());
                assertFalse(container.isRunning());
            }
        }
    }

    @Test void onlyOrderingRetryAndDeadLetterTopicsRemain() {
        com.leung.config.KafkaTopicConfig config = new com.leung.config.KafkaTopicConfig(3, 2);
        java.util.Set<String> topics = new java.util.HashSet<>();
        topics.add(config.orderCreatedTopic().name());
        topics.add(config.orderRetryTopic().name());
        topics.add(config.orderDlqTopic().name());
        assertEquals(3, topics.size());
        assertFalse(topics.contains("order.cancel"));
        // 删除源文件后必须clean构建，防止旧监听器class残留在最终包中。
        assertThrows(ClassNotFoundException.class, () -> Class.forName("com.leung.mq.OrderCancelConsumer"));
        assertThrows(ClassNotFoundException.class, () -> Class.forName("com.leung.dto.mq.OrderCancelMessage"));
    }

    @Configuration
    @EnableKafka
    static class KafkaConfiguration {
        @Bean
        @SuppressWarnings("unchecked")
        ConcurrentKafkaListenerContainerFactory<String, String> kafkaListenerContainerFactory() {
            ConcurrentKafkaListenerContainerFactory<String, String> factory = new ConcurrentKafkaListenerContainerFactory<>();
            factory.setConsumerFactory(mock(ConsumerFactory.class));
            factory.setAutoStartup(true);
            return factory;
        }
    }
}
