package com.leung.mq;

import cn.hutool.json.JSONUtil;
import com.leung.config.OrderOutboxProperties;
import com.leung.dto.mq.OrderTimeoutCheckMessage;
import com.leung.entity.OrderOutbox;
import lombok.RequiredArgsConstructor;
import org.apache.rocketmq.client.apis.ClientConfiguration;
import org.apache.rocketmq.client.apis.ClientServiceProvider;
import org.apache.rocketmq.client.apis.message.Message;
import org.apache.rocketmq.client.apis.producer.Producer;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import javax.annotation.PreDestroy;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.ZoneId;

/** 只负责到期检查消息的同步发送，不修改Outbox、不消费消息、不取消订单。 */
@Component
@ConditionalOnProperty(name = "leung.outbox.enabled", havingValue = "true")
@RequiredArgsConstructor
public class RocketMqTimeoutPublisher implements AutoCloseable {
    private final OrderOutboxProperties properties;
    private Producer producer;

    public String send(OrderOutbox event) throws Exception {
        long delivery = validate(event);
        ClientServiceProvider provider = ClientServiceProvider.loadService();
        Message message = provider.newMessageBuilder().setTopic(properties.getTopic())
                .setTag(OrderOutbox.ORDER_TIMEOUT_CHECK).setKeys(event.getEventId())
                // 即使原截止时间已过，也沿用这个时间；服务端应立即让其可消费，不能重新加十五分钟。
                .setDeliveryTimestamp(delivery)
                .setBody(event.getPayload().getBytes(StandardCharsets.UTF_8)).build();
        return producer().send(message).getMessageId().toString();
    }

    /** 数据错误应进入FAILED而非盲目发送；尤其防止超出定时范围的未来时间被服务端立即投递。 */
    public long validate(OrderOutbox event) {
        if (!OrderOutbox.ORDER_TIMEOUT_CHECK.equals(event.getEventType()) || event.getOrderId() == null
                || event.getOrderId() <= 0 || event.getDeliverAt() == null || event.getEventId() == null
                || event.getPayload() == null) throw new IllegalArgumentException("到期事件缺少有效字段");
        long delivery = event.getDeliverAt().atZone(ZoneId.of("Asia/Shanghai")).toInstant().toEpochMilli();
        OrderTimeoutCheckMessage body;
        try { body = JSONUtil.toBean(event.getPayload(), OrderTimeoutCheckMessage.class); }
        catch (Exception e) { throw new IllegalArgumentException("事件正文不是有效JSON", e); }
        if (body == null || !event.getEventId().equals(body.getEventId())
                || !String.valueOf(event.getOrderId()).equals(body.getOrderId())
                || !Long.valueOf(delivery).equals(body.getExpireAt())
                || delivery - System.currentTimeMillis() > Duration.ofHours(24).toMillis()) {
            throw new IllegalArgumentException("事件身份或截止时间不一致，或超过二十四小时定时范围");
        }
        return delivery;
    }

    /** 首次发送时才建立SDK连接：RocketMQ故障不阻止商城启动，失败保留给Outbox重试。 */
    private synchronized Producer producer() throws Exception {
        if (producer == null) {
            ClientConfiguration config = ClientConfiguration.newBuilder().setEndpoints(properties.getEndpoints())
                    .enableSsl(properties.isSslEnabled())
                    .setRequestTimeout(Duration.ofMillis(properties.getRequestTimeoutMs())).build();
            producer = ClientServiceProvider.loadService().newProducerBuilder().setClientConfiguration(config)
                    .setTopics(properties.getTopic()).setMaxAttempts(1).build();
        }
        return producer;
    }

    @PreDestroy
    @Override
    public synchronized void close() throws Exception {
        if (producer != null) producer.close();
    }
}
