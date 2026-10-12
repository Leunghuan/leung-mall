package com.leung.config;

import com.leung.constant.KafkaTopics;
import org.apache.kafka.clients.admin.NewTopic;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.config.TopicBuilder;

/**
 * 声明 4 个 Topic，应用启动时由 KafkaAdmin 自动创建。
 *
 * <p><b>副本 3 + min.insync.replicas 2 + 生产者 acks=all</b> 这三样凑齐才是真正的"不丢"：
 * 挂一个 broker 时 ISR 还剩 2 个，写入照常；挂两个时 ISR 掉到 1，
 * 生产者会拿到 NotEnoughReplicasException —— 用可用性换持久性。
 * 少任何一样都会退化：只有 acks=all 而没有 min.insync.replicas，等于没约束。
 *
 * <p>min.insync.replicas 在 broker 侧也配了（compose 里的 KAFKA_MIN_INSYNC_REPLICAS=2）。
 * 这里再显式写一遍是为了两件事：读代码时不用去翻 broker 配置；
 * 以及哪天集群重建漏了那个环境变量，topic 自己还带着兜底。
 *
 * <p><b>边界</b>：三个 broker 跑在同一台虚拟机上，只防进程级故障，不防宿主机故障。
 * VM 挂了或磁盘坏了，三个副本一起没。真正的容灾要跨机架或跨可用区。
 */
@Configuration
public class KafkaTopicConfig {

    /** 副本数。单 broker 环境下只能是 1，那样 min.insync.replicas 就形同虚设了 */
    private static final int REPLICAS = 3;

    /** 至少要这么多个副本同步上，才允许写入。挂一个还能写，挂两个就拒 */
    private static final String MIN_INSYNC_REPLICAS = "2";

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
                .replicas(REPLICAS)
                .config("min.insync.replicas", MIN_INSYNC_REPLICAS)
                .build();
    }
}
