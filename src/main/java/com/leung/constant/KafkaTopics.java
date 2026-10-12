package com.leung.constant;

/**
 * Kafka Topic 名称。
 *
 * <p>分区与 key 的选择理由：
 * <ul>
 *   <li>{@code order.created} 给 6 个分区 —— 分区数是消费并发的上限，目标 3 个消费线程，留一倍余量。</li>
 *   <li>key 统一用 userId —— Kafka 只保证分区内有序，同 key 进同分区，
 *       同一用户的消费严格串行，从根上消除"同用户并发下单"的竞态。</li>
 *   <li>{@code order.dlq} 给 1 个分区 —— 死信量极小，且要按顺序人工排查。</li>
 * </ul>
 */
public final class KafkaTopics {

    /** 秒杀下单事件。key = userId */
    public static final String ORDER_CREATED = "order.created";

    /** 落库失败后的退避重试。key = userId */
    public static final String ORDER_RETRY = "order.retry";

    /** 超时未支付取消。key = userId */
    public static final String ORDER_CANCEL = "order.cancel";

    /** 重试超限的死信，人工处理。key = orderId */
    public static final String ORDER_DLQ = "order.dlq";

    private KafkaTopics() {
    }
}
