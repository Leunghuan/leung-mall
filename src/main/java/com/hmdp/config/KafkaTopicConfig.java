package com.hmdp.config;

import com.hmdp.constant.KafkaTopics;
import org.apache.kafka.clients.admin.NewTopic;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.config.TopicBuilder;

/**
 * 声明 4 个 Topic，应用启动时由 KafkaAdmin 自动创建。
 *
 * <p>副本数必须是 1：当前只有一个 broker。写 3 的话这几个 Topic 永远建不起来，
 * 应用会卡在启动阶段（内建的 __consumer_offsets 也会因为同样原因失败）。
 *
 * <p>注意：启动时 Kafka 连不上只会打一条 WARN，不会让应用起不来
 * （KafkaAdmin 默认 fatalIfBrokerNotAvailable=false）。
 */
@Configuration
public class KafkaTopicConfig {

    @Bean
    public NewTopic orderCreatedTopic() {
        return TopicBuilder.name(KafkaTopics.ORDER_CREATED).partitions(6).replicas(1).build();
    }

    @Bean
    public NewTopic orderRetryTopic() {
        return TopicBuilder.name(KafkaTopics.ORDER_RETRY).partitions(3).replicas(1).build();
    }

    @Bean
    public NewTopic orderCancelTopic() {
        return TopicBuilder.name(KafkaTopics.ORDER_CANCEL).partitions(3).replicas(1).build();
    }

    @Bean
    public NewTopic orderDlqTopic() {
        return TopicBuilder.name(KafkaTopics.ORDER_DLQ).partitions(1).replicas(1).build();
    }
}
