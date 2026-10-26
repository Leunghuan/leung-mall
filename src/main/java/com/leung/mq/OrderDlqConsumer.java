package com.leung.mq;

import cn.hutool.json.JSONUtil;
import com.leung.constant.KafkaTopics;
import com.leung.dto.mq.OrderDlqMessage;
import com.leung.entity.MqDeadLetter;
import com.leung.mapper.MqDeadLetterMapper;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.support.Acknowledgment;
import org.springframework.stereotype.Component;

import javax.annotation.Resource;
import java.util.UUID;

/**
 * 死信消费者：把死信落进 tb_mq_dead_letter 然后 ack，不做业务判断、不重试。
 * 不需要幂等：这是给人排查用的 append-only 表，重复一行无害。
 */
@Slf4j
@Component
public class OrderDlqConsumer {

    @Resource
    private MqDeadLetterMapper deadLetterMapper;
    @Resource
    private MeterRegistry meterRegistry;

    @KafkaListener(topics = KafkaTopics.ORDER_DLQ, autoStartup = "${leung.order.consumer-enabled:true}")
    public void onMessage(String payload, Acknowledgment ack) {
        OrderDlqMessage dlq = JSONUtil.toBean(payload, OrderDlqMessage.class);

        MqDeadLetter row = new MqDeadLetter()
                .setMsgId(msgId(dlq))
                .setTopic(dlq.getOriginalTopic() == null ? KafkaTopics.ORDER_CREATED : dlq.getOriginalTopic())
                .setPayload(dlq.getPayload())
                .setErrorMsg(dlq.getErrorMsg())
                .setRetryCount(dlq.getRetryCount() == null ? 0 : dlq.getRetryCount())
                .setStatus(0);
        deadLetterMapper.insert(row);

        // 有这条指标，/actuator/prometheus 上就能看到死信数随时间
        meterRegistry.counter("mq_dlq_total").increment();

        log.error("死信入库 id={} orderId={} retryCount={} 原因={}",
                row.getId(), dlq.getOrderId(), row.getRetryCount(), row.getErrorMsg());

        ack.acknowledge();
    }

    /** 消息体坏到解析不出 orderId 时，用一个占位 id，别让 NOT NULL 列挡住入库 */
    private String msgId(OrderDlqMessage dlq) {
        return dlq.getOrderId() == null ? "unknown-" + UUID.randomUUID() : String.valueOf(dlq.getOrderId());
    }
}
