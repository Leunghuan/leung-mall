package com.leung.mq;

import cn.hutool.json.JSONUtil;
import com.leung.constant.KafkaTopics;
import com.leung.dto.mq.OrderCreatedMessage;
import lombok.extern.slf4j.Slf4j;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.support.Acknowledgment;
import org.springframework.stereotype.Component;

import javax.annotation.Resource;

/**
 * 重试链的消费端，退避在这里 sleep。
 *
 * <p>用独立 topic 而不是原地重试：原地重试会阻塞 order.created 的分区，
 * 退避时长还受 max.poll.interval.ms 约束；睡 order.retry 只影响重试消息自己。
 */
@Slf4j
@Component
public class OrderRetryConsumer {

    @Resource
    private OrderMessageHandler handler;

    @KafkaListener(topics = KafkaTopics.ORDER_RETRY, autoStartup = "${leung.order.consumer-enabled:true}")
    public void onRetry(String payload, Acknowledgment ack) {
        int round = roundOf(payload);
        long backoff = backoffMillis(round);
        if (backoff > 0) {
            log.info("重试退避 {}ms round={}", backoff, round);
            sleep(backoff);
        }
        handler.handle(payload, ack, KafkaTopics.ORDER_RETRY);
    }

    /** round 1 → 1s，round 2 → 2s，round 3 → 4s */
    private long backoffMillis(int round) {
        if (round <= 1) {
            return 1000L;
        }
        return 1000L * (1L << (round - 1));
    }

    private int roundOf(String payload) {
        try {
            OrderCreatedMessage msg = JSONUtil.toBean(payload, OrderCreatedMessage.class);
            return msg.round();
        } catch (Exception e) {
            // 解析不了就交给 handler，它会直接判成死信
            return 1;
        }
    }

    private void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("重试退避被中断", e);
        }
    }
}
