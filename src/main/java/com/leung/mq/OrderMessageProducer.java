package com.leung.mq;

import cn.hutool.json.JSONUtil;
import com.leung.constant.KafkaTopics;
import com.leung.dto.mq.OrderCancelMessage;
import com.leung.dto.mq.OrderCreatedMessage;
import com.leung.dto.mq.OrderDlqMessage;
import lombok.extern.slf4j.Slf4j;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Component;

import javax.annotation.Resource;
import java.util.concurrent.TimeUnit;

/**
 * 订单事件的生产端。key 统一用 userId：同 key 进同分区，同一个用户的事件严格串行。
 *
 * <p>同步还是异步按"失败后能不能重来"分：order.created 在请求链路上，异步发；
 * 重试/取消/死信三条路必须同步，因为调用方要拿到"发出去了"才敢 ack 原消息。
 */
@Slf4j
@Component
public class OrderMessageProducer {

    @Resource
    private KafkaTemplate<String, String> kafkaTemplate;

    /** 下单事件 */
    public void sendCreated(OrderCreatedMessage msg) {
        sendAsync(KafkaTopics.ORDER_CREATED, key(msg), JSONUtil.toJsonStr(msg));
    }

    /** 落库失败后的重试。key 仍然是 userId，保证同一用户的事件始终有序 */
    public void sendRetry(OrderCreatedMessage msg) {
        sendSync(KafkaTopics.ORDER_RETRY, key(msg), JSONUtil.toJsonStr(msg));
    }

    /** 超时取消。同步发，原因见 sendSync */
    public void sendCancel(OrderCancelMessage msg) {
        sendSync(KafkaTopics.ORDER_CANCEL, String.valueOf(msg.getUserId()), JSONUtil.toJsonStr(msg));
    }

    /** 死信。key 用 orderId，和 KafkaTopics 里的约定一致 */
    public void sendDlq(OrderDlqMessage msg) {
        sendSync(KafkaTopics.ORDER_DLQ, String.valueOf(msg.getOrderId()), JSONUtil.toJsonStr(msg));
    }

    private String key(OrderCreatedMessage msg) {
        return String.valueOf(msg.getUserId());
    }

    /** 异步发：不在请求线程上等 broker 确认。代价是"Redis 已扣、消息没发出去"的窗口真实存在，交给对账兜。 */
    private void sendAsync(String topic, String key, String payload) {
        kafkaTemplate.send(topic, key, payload).addCallback(
                ok -> {
                    if (log.isDebugEnabled()) {
                        log.debug("已发送 topic={} key={} partition={} offset={}", topic, key,
                                ok.getRecordMetadata().partition(), ok.getRecordMetadata().offset());
                    }
                },
                ex -> log.error("发送失败 topic={} key={} payload={}", topic, key, payload, ex));
    }

    /**
     * 同步发。异步发 + 立刻 ack 的话，broker 一抖这条就从"待重试"变成"静默丢单"。
     * 发送失败抛异常，调用方自然不 ack，原消息会被重新投递。
     */
    private void sendSync(String topic, String key, String payload) {
        try {
            kafkaTemplate.send(topic, key, payload).get(5, TimeUnit.SECONDS);
        } catch (Exception e) {
            throw new IllegalStateException("发送 " + topic + " 失败，key=" + key, e);
        }
    }
}
