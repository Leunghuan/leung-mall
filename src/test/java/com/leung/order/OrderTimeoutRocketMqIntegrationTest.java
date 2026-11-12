package com.leung.order;

import com.leung.config.OrderOutboxProperties;
import com.leung.config.OrderTimeoutConsumerProperties;
import com.leung.entity.OrderOutbox;
import com.leung.mq.RocketMqTimeoutConsumer;
import com.leung.mq.RocketMqTimeoutPublisher;
import com.leung.service.OrderTimeoutHandler;
import com.leung.task.OrderOutboxRelay;
import org.apache.rocketmq.client.apis.ClientConfiguration;
import org.apache.rocketmq.client.apis.ClientServiceProvider;
import org.apache.rocketmq.client.apis.consumer.*;
import org.apache.rocketmq.client.apis.message.MessageView;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.Collections;
import java.util.Map;
import java.util.HashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicBoolean;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 独立实验Topic+H2真实事务；真实Broker重投验证ACK空窗，不访问商城业务库。 */
@EnabledIfEnvironmentVariable(named = "STAGE7_ROCKETMQ_ENDPOINTS", matches = ".+")
class OrderTimeoutRocketMqIntegrationTest {
    @Test void timedCloseAndRealUnackedRedeliveryConverge() throws Exception {
        String endpoint = System.getenv("STAGE7_ROCKETMQ_ENDPOINTS");
        ClientServiceProvider provider = ClientServiceProvider.loadService();
        ClientConfiguration config = ClientConfiguration.newBuilder().setEndpoints(endpoint).enableSsl(false)
                .setRequestTimeout(Duration.ofSeconds(10)).build();
        try (StageTwoDatabase db = new StageTwoDatabase();
             SimpleConsumer client = provider.newSimpleConsumerBuilder().setClientConfiguration(config)
                     .setConsumerGroup("lab-timeout-step7-group").setAwaitDuration(Duration.ofSeconds(5))
                     .setSubscriptionExpressions(Collections.singletonMap("lab-timeout-step7",
                             new FilterExpression(OrderOutbox.ORDER_TIMEOUT_CHECK, FilterExpressionType.TAG))).build()) {
            long id = System.currentTimeMillis();
            for (long orderId = id; orderId < id + 8; orderId++) {
                OrderTimeoutConsumerTest.create(db, orderId, 8);
                OrderOutbox event = db.outbox.selectOne(com.baomidou.mybatisplus.core.toolkit.Wrappers.<OrderOutbox>lambdaQuery()
                        .eq(OrderOutbox::getOrderId, orderId).eq(OrderOutbox::getEventType, OrderOutbox.ORDER_TIMEOUT_CHECK));
                LocalDateTime expires = db.orders.selectById(orderId).getExpireAt();
                event.setDeliverAt(expires);
                event.setPayload(cn.hutool.json.JSONUtil.toJsonStr(new com.leung.dto.mq.OrderTimeoutCheckMessage(
                        event.getEventId(), String.valueOf(orderId),
                        expires.atZone(java.time.ZoneId.of("Asia/Shanghai")).toInstant().toEpochMilli())));
                db.outbox.updateById(event);
            }
            db.outboxProperties.setEnabled(true);
            db.outboxProperties.setEndpoints(endpoint);
            db.outboxProperties.setTopic("lab-timeout-step7");
            // 测试替身只截断第一次ACK，不发送给Broker；后续确实依赖真实不可见期结束后重投。
            SimpleConsumer forwarding = mock(SimpleConsumer.class);
            when(forwarding.receive(anyInt(), any())).thenAnswer(call -> client.receive(call.getArgument(0), Duration.ofSeconds(10)));
            AtomicBoolean first = new AtomicBoolean(true);
            AtomicInteger confirmed = new AtomicInteger();
            doAnswer(call -> {
                if (first.getAndSet(false)) throw new IllegalStateException("模拟关单提交后进程未发ACK");
                client.ack(call.getArgument(0)); confirmed.incrementAndGet(); return null;
            }).when(forwarding).ack(any());
            RocketMqTimeoutConsumer worker = new RocketMqTimeoutConsumer(new OrderOutboxProperties(),
                    new OrderTimeoutConsumerProperties(), new OrderTimeoutHandler(db.closeService));
            try (RocketMqTimeoutConsumer managedWorker = worker;
                 RocketMqTimeoutPublisher publisher = new RocketMqTimeoutPublisher(db.outboxProperties)) {
                new OrderOutboxRelay(db.outboxService, publisher, db.outboxProperties).relayOnce();
                long stop = System.nanoTime() + Duration.ofSeconds(75).toNanos();
                while (db.jdbc.queryForObject("SELECT COUNT(*) FROM tb_voucher_order WHERE status=4", Integer.class) < 8
                        && System.nanoTime() < stop) worker.consume(forwarding);
                assertFalse(first.get(), "未收到首次到期检查");
                assertEquals(Integer.valueOf(4), db.orders.selectById(id).getStatus());
                assertEquals(10, db.stock());
                assertEquals(8, db.jdbc.queryForObject("SELECT COUNT(*) FROM tb_order_outbox WHERE event_type='REDIS_STOCK_RELEASE'", Integer.class).intValue());
                // 下一次接收必须是Broker真实重投；同一messageId由下面的captor核对。
                org.mockito.ArgumentCaptor<MessageView> views = org.mockito.ArgumentCaptor.forClass(MessageView.class);
                while (System.nanoTime() < stop) {
                    worker.consume(forwarding);
                    if (confirmed.get() >= 8) break;
                }
                verify(forwarding, times(9)).ack(views.capture());
                assertEquals(8, confirmed.get());
                Map<String, Integer> deliveries = new HashMap<>();
                for (MessageView view : views.getAllValues()) deliveries.merge(view.getMessageId().toString(), 1, Integer::sum);
                assertEquals(8, deliveries.size());
                assertEquals(1, deliveries.values().stream().filter(count -> count == 2).count());
                verify(forwarding, atLeastOnce()).receive(eq(8), any());
                assertEquals(10, db.stock());
                assertEquals(8, db.jdbc.queryForObject("SELECT COUNT(*) FROM tb_order_outbox WHERE event_type='REDIS_STOCK_RELEASE'", Integer.class).intValue());
                System.out.println("[TIMEOUT_CONSUMER_REAL_PASS] timedClose=true brokerRedelivery=true stock=10 releaseTasks=8 receiveLimit=8 confirmedAcks=8 ackAfterCommit=true");
            }
        }
    }
}
