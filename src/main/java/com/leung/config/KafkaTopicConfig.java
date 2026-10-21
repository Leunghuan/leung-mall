package com.leung.config;

import com.leung.constant.KafkaTopics;
import org.apache.kafka.clients.admin.NewTopic;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.kafka.config.TopicBuilder;

/**
 * 声明四个 Topic。dev 单节点使用 1 副本/1 ISR，cluster 演练使用 3 副本/2 ISR。
 * 结合生产者 acks=all，在 ISR 不足时拒绝写入，不能据此承诺绝对不丢消息。
 * 已有 Topic 的副本分配需要单独迁移，不能仅靠修改本类完成。
 * 三个 broker 放在同一台机器上也不能防机器或磁盘整体故障。
 */
@Configuration
public class KafkaTopicConfig {

    /** 副本数必须与实际 broker 部署匹配。 */
    private final int replicas;

    /** 写入要求的最小同步副本数，不能大于副本总数。 */
    private final int minInsyncReplicas;

    public KafkaTopicConfig(@Value("${leung.kafka.replicas:3}") int replicas,
                            @Value("${leung.kafka.min-insync-replicas:2}") int minInsyncReplicas) {
        if (replicas < 1 || replicas > Short.MAX_VALUE || minInsyncReplicas < 1 || minInsyncReplicas > replicas) {
            throw new IllegalArgumentException("Kafka 副本数和 min.insync.replicas 配置不合法");
        }
        this.replicas = replicas;
        this.minInsyncReplicas = minInsyncReplicas;
    }

    @Bean
    public NewTopic orderCreatedTopic() {
        return newTopic(KafkaTopics.ORDER_CREATED, 6);
    }

    @Bean
    public NewTopic orderRetryTopic() {
        return newTopic(KafkaTopics.ORDER_RETRY, 3);
    }

    @Bean
    public NewTopic orderCancelTopic() {
        return newTopic(KafkaTopics.ORDER_CANCEL, 3);
    }

    @Bean
    public NewTopic orderDlqTopic() {
        return newTopic(KafkaTopics.ORDER_DLQ, 1);
    }

    private NewTopic newTopic(String name, int partitions) {
        return TopicBuilder.name(name)
                .partitions(partitions)
                .replicas(replicas)
                .config("min.insync.replicas", String.valueOf(minInsyncReplicas))
                .build();
    }
}
