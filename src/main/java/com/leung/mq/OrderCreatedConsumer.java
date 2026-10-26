package com.leung.mq;

import com.leung.constant.KafkaTopics;
import lombok.extern.slf4j.Slf4j;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.support.Acknowledgment;
import org.springframework.stereotype.Component;

import javax.annotation.Resource;

/**
 * 下单消息的消费者。只负责接住消息交给 OrderMessageHandler，
 * 分流逻辑和 {@link OrderRetryConsumer} 共用一份。并发度在 application.yaml 里配。
 */
@Slf4j
@Component
public class OrderCreatedConsumer {

    @Resource
    private OrderMessageHandler handler;

    @KafkaListener(topics = KafkaTopics.ORDER_CREATED, autoStartup = "${leung.order.consumer-enabled:true}")
    public void onMessage(String payload, Acknowledgment ack) {
        handler.handle(payload, ack, KafkaTopics.ORDER_CREATED);
    }
}
