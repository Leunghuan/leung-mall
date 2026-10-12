package com.leung.config;

import cn.hutool.json.JSONUtil;
import com.leung.dto.mq.OrderCreatedMessage;
import com.leung.dto.mq.OrderDlqMessage;
import com.leung.mq.OrderMessageHandler;
import com.leung.mq.OrderMessageProducer;
import lombok.extern.slf4j.Slf4j;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.kafka.config.ConcurrentKafkaListenerContainerFactory;
import org.springframework.kafka.listener.SeekToCurrentErrorHandler;
import org.springframework.util.backoff.ExponentialBackOff;

/**
 * Kafka 错误处理器：兜底用。
 *
 * <p>项目原来一个 ErrorHandler 都没配，而"没配时装的是哪个"在 spring-kafka 2.5.14 里
 * 翻字节码都找不到实例化点。显式配上一个，把不确定性消掉。
 *
 * <p>它只接 listener 方法体外部的异常（反序列化、参数绑定、ack 失败）；
 * 方法体内部的异常由 {@link OrderMessageHandler} 分流，走不到这里。
 * 用 SeekToCurrentErrorHandler 是因为 DefaultErrorHandler 要 spring-kafka 2.8+。
 */
@Slf4j
@Configuration
public class KafkaErrorHandlerConfig {

    @Bean
    public SeekToCurrentErrorHandler kafkaErrorHandler(OrderMessageProducer producer) {
        // 1s → 2s → 4s，累计 7s 之后放弃
        ExponentialBackOff backOff = new ExponentialBackOff(1000L, 2.0);
        // 没有 ExponentialBackOffWithMaxRetries（Spring 5.3+ 才有），用总时长兜住次数
        backOff.setMaxElapsedTime(7000L);

        SeekToCurrentErrorHandler handler = new SeekToCurrentErrorHandler(
                (record, ex) -> producer.sendDlq(toDlq(record, ex)), backOff);
        // 幂等命中不该重试：重试一万次结果一样
        handler.addNotRetryableException(DuplicateKeyException.class);
        return handler;
    }

    /**
     * 挂到 Boot 自动配置出来的那个 kafkaListenerContainerFactory 上。
     *
     * <p>这一步不能省：只声明一个 ErrorHandler Bean，并不保证它会被用到容器上。
     * 显式 set 一次，启动日志里也会打出来，省得以后靠猜。
     */
    @Autowired
    public void mountOnListenerFactory(ConcurrentKafkaListenerContainerFactory<?, ?> factory,
                                       SeekToCurrentErrorHandler handler) {
        factory.setErrorHandler(handler);
        log.info("Kafka 错误处理器已挂载：{}（兜底用；方法体内的异常由 OrderMessageHandler 显式分流）",
                handler.getClass().getSimpleName());
    }

    private OrderDlqMessage toDlq(ConsumerRecord<?, ?> record, Exception ex) {
        String payload = record.value() == null ? null : String.valueOf(record.value());

        Long orderId = null;
        try {
            OrderCreatedMessage msg = JSONUtil.toBean(payload, OrderCreatedMessage.class);
            if (msg != null) {
                orderId = msg.getOrderId();
            }
        } catch (Exception ignore) {
            // 解析不出来就留空，死信表里会用占位 msg_id
        }

        String errorMsg = ex == null ? null : ex.toString();
        if (errorMsg != null && errorMsg.length() > 1000) {
            errorMsg = errorMsg.substring(0, 1000);
        }

        return OrderDlqMessage.builder()
                .orderId(orderId)
                .originalTopic(record.topic())
                .payload(payload)
                .errorMsg(errorMsg)
                .retryCount(OrderMessageHandler.MAX_RETRY)
                .build();
    }
}
