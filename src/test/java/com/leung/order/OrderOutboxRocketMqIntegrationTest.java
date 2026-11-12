package com.leung.order;

import cn.hutool.json.JSONUtil;
import com.leung.dto.mq.OrderTimeoutCheckMessage;
import com.leung.entity.OrderOutbox;
import com.leung.mq.RocketMqTimeoutPublisher;
import com.leung.task.OrderOutboxRelay;
import org.apache.rocketmq.client.apis.ClientConfiguration;
import org.apache.rocketmq.client.apis.ClientServiceProvider;
import org.apache.rocketmq.client.apis.consumer.FilterExpression;
import org.apache.rocketmq.client.apis.consumer.FilterExpressionType;
import org.apache.rocketmq.client.apis.consumer.SimpleConsumer;
import org.apache.rocketmq.client.apis.message.MessageView;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.Collections;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

/** H2专用Outbox+真实RocketMQ；不启动商城、不写业务库，测试消费者只校验和ACK实验消息。 */
@EnabledIfEnvironmentVariable(named = "STAGE3_ROCKETMQ_ENDPOINTS", matches = ".+")
class OrderOutboxRocketMqIntegrationTest {
    @Test void realRelaySendsFutureAndAlreadyExpiredChecksWithoutExtendingDeadline() throws Exception {
        String endpoint = System.getenv("STAGE3_ROCKETMQ_ENDPOINTS");
        ClientConfiguration config = ClientConfiguration.newBuilder().setEndpoints(endpoint)
                .enableSsl(false).setRequestTimeout(Duration.ofSeconds(10)).build();
        ClientServiceProvider provider = ClientServiceProvider.loadService();
        try (StageTwoDatabase db = new StageTwoDatabase();
             SimpleConsumer consumer = provider.newSimpleConsumerBuilder().setClientConfiguration(config)
                     .setConsumerGroup("lab-outbox-step4-group").setAwaitDuration(Duration.ofSeconds(5))
                     .setSubscriptionExpressions(Collections.singletonMap("lab-outbox-step4",
                             new FilterExpression(OrderOutbox.ORDER_TIMEOUT_CHECK, FilterExpressionType.TAG))).build()) {
            db.outboxProperties.setEnabled(true);
            db.outboxProperties.setEndpoints(endpoint);
            db.outboxProperties.setTopic("lab-outbox-step4");
            // 正式投递器直接用于验收；不启动其后台线程。
            try (RocketMqTimeoutPublisher publisher = new RocketMqTimeoutPublisher(db.outboxProperties)) {
                OrderOutboxRelay relay = new OrderOutboxRelay(db.outboxService, publisher, db.outboxProperties);
                long base = System.currentTimeMillis();
                OrderOutbox future = prepare(db, base, 10);
                relay.relayOnce();
                assertEquals(OrderOutbox.SUCCEEDED, db.outbox.selectById(future.getId()).getStatus());
                receiveAndCheck(consumer, future, true);
                OrderOutbox expired = prepare(db, base + 1, -5);
                relay.relayOnce();
                assertEquals(OrderOutbox.SUCCEEDED, db.outbox.selectById(expired.getId()).getStatus());
                receiveAndCheck(consumer, expired, false);
                assertEquals(0, db.countOrders());
                System.out.println("[OUTBOX_REAL_PASS] 两条实验事件发送、定时/过期可见及ACK通过，未创建业务订单");
            }
        }
    }

    private OrderOutbox prepare(StageTwoDatabase db, long id, int seconds) {
        OrderOutbox event = OrderOutboxRelayTest.event(id);
        event.setDeliverAt(LocalDateTime.now(ZoneId.of("Asia/Shanghai")).withNano(0).plusSeconds(seconds));
        long deadline = event.getDeliverAt().atZone(ZoneId.of("Asia/Shanghai")).toInstant().toEpochMilli();
        event.setPayload(JSONUtil.toJsonStr(new OrderTimeoutCheckMessage(event.getEventId(), String.valueOf(id), deadline)));
        db.outbox.insert(event);
        return event;
    }

    private void receiveAndCheck(SimpleConsumer consumer, OrderOutbox event, boolean scheduled) throws Exception {
        long target = event.getDeliverAt().atZone(ZoneId.of("Asia/Shanghai")).toInstant().toEpochMilli();
        long waitUntil = System.nanoTime() + Duration.ofSeconds(60).toNanos();
        while (System.nanoTime() < waitUntil) {
            List<MessageView> messages = consumer.receive(8, Duration.ofSeconds(30));
            for (MessageView message : messages) {
                if (!message.getKeys().contains(event.getEventId())) {
                    consumer.ack(message); // 专用实验组中的旧实验消息，不用于判定本次成功。
                    continue;
                }
                long receivedAt = System.currentTimeMillis();
                assertEquals(event.getPayload(), StandardCharsets.UTF_8.decode(message.getBody()).toString());
                assertEquals(Long.valueOf(target), message.getDeliveryTimestamp().get());
                if (scheduled) assertTrue(receivedAt >= target - 1000, "定时消息不能立即提前到达");
                assertTrue(receivedAt - target < 30000, "本次实验超过接收窗口");
                consumer.ack(message);
                System.out.println("[OUTBOX_REAL_RECEIVED] eventId=" + event.getEventId() + " messageId="
                        + message.getMessageId() + " scheduled=" + scheduled + " lateMs=" + (receivedAt - target));
                return;
            }
        }
        fail("未收到实验事件：" + event.getEventId());
    }
}
