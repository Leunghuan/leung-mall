package com.leung.mq;

import cn.hutool.json.JSONUtil;
import com.leung.config.OrderPipelineProperties;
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
 * 建单由后台转投和对账调用，统一等 broker 确认后返回；请求线程只写 Redis。
 * key 按 userId 分区，但不同 Topic 之间不保证全局顺序，业务仍需幂等与状态竞争。
 */
@Slf4j
@Component
public class OrderMessageProducer {

    @Resource
    private KafkaTemplate<String, String> kafkaTemplate;
    @Resource
    private OrderPipelineProperties properties;

    /** 下单事件 */
    public void sendCreated(OrderCreatedMessage msg) {
        sendCreatedConfirmed(msg);
    }

    /** 返回意味着 broker 已确认，不代表消费者已经建单；超时也不等于 broker 一定没收到。 */
    public void sendCreatedConfirmed(OrderCreatedMessage msg) {
        sendSync(KafkaTopics.ORDER_CREATED, key(msg), JSONUtil.toJsonStr(msg));
    }

    /** 落库失败后的重试仍按 userId 分区；跨 Topic 的重复和乱序由业务状态处理。 */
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

    /**
     * 同步发。异步发 + 立刻 ack 的话，broker 一抖这条就从"待重试"变成"静默丢单"。
     * 发送失败抛异常，调用方自然不 ack，原消息会被重新投递。
     */
    private void sendSync(String topic, String key, String payload) {
        try {
            kafkaTemplate.send(topic, key, payload).get(properties.getKafkaConfirmTimeoutMs(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("等待 Kafka 确认被中断，保留待重试状态", e);
        } catch (Exception e) {
            throw new IllegalStateException("发送 " + topic + " 失败，key=" + key, e);
        }
    }
}
