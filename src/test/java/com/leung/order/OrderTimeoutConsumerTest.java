package com.leung.order;

import cn.hutool.json.JSONUtil;
import com.leung.config.OrderOutboxProperties;
import com.leung.config.OrderTimeoutConsumerProperties;
import com.leung.dto.OrderCloseResult;
import com.leung.dto.mq.OrderTimeoutCheckMessage;
import com.leung.entity.OrderOutbox;
import com.leung.mq.RocketMqTimeoutConsumer;
import com.leung.service.OrderCloseService;
import com.leung.service.OrderTimeoutHandler;
import org.apache.rocketmq.client.apis.consumer.SimpleConsumer;
import org.apache.rocketmq.client.apis.message.MessageView;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Collections;
import java.util.Optional;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 验证显式ACK时机；数据库行为使用真实MBPlus与Spring事务，消息网络由独立实验覆盖。 */
class OrderTimeoutConsumerTest {
    private final java.util.List<RocketMqTimeoutConsumer> workers = new java.util.ArrayList<>();
    @org.junit.jupiter.api.AfterEach void stopWorkers() throws Exception {
        for (RocketMqTimeoutConsumer worker : workers) worker.close();
    }
    static void create(StageTwoDatabase db, long id, int seconds) {
        db.service.create(com.leung.dto.mq.OrderCreatedMessage.builder().orderId(id).userId(id).voucherId(1L)
                .reservedAt(db.clock.millis()).createTime(db.clock.millis()).build());
        // 隔离夹具缩短期限，不修改正式十五分钟配置。
        db.jdbc.update("UPDATE tb_voucher_order SET expire_at=TIMESTAMPADD(SECOND,?,CURRENT_TIMESTAMP) WHERE id=?", seconds, id);
    }
    static int releaseCount(StageTwoDatabase db, long id) {
        return db.jdbc.queryForObject("SELECT COUNT(*) FROM tb_order_outbox WHERE order_id=? AND event_type='REDIS_STOCK_RELEASE'", Integer.class, id);
    }
    static String payload(long id) {
        return JSONUtil.toJsonStr(new OrderTimeoutCheckMessage(OrderOutbox.ORDER_TIMEOUT_CHECK + ":" + id,
                String.valueOf(id), System.currentTimeMillis()));
    }
    static MessageView message(String body) {
        MessageView view = mock(MessageView.class);
        when(view.getBody()).thenReturn(ByteBuffer.wrap(body.getBytes(StandardCharsets.UTF_8)));
        when(view.getTag()).thenReturn(Optional.of(OrderOutbox.ORDER_TIMEOUT_CHECK));
        return view;
    }
    static SimpleConsumer client(MessageView message) throws Exception {
        SimpleConsumer client = mock(SimpleConsumer.class);
        when(client.receive(8, Duration.ofSeconds(30))).thenReturn(Collections.singletonList(message));
        return client;
    }
    RocketMqTimeoutConsumer worker(OrderTimeoutHandler handler) {
        RocketMqTimeoutConsumer worker = new RocketMqTimeoutConsumer(new OrderOutboxProperties(), new OrderTimeoutConsumerProperties(), handler);
        workers.add(worker);
        return worker;
    }

    @Test void ackAfterCommitAndLostAckDoesNotRepeatStockReturn() throws Exception {
        try (StageTwoDatabase db = new StageTwoDatabase()) {
            create(db, 656736508564209669L, -2);
            MessageView message = message(payload(656736508564209669L));
            SimpleConsumer client = client(message);
            doAnswer(call -> {
                assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
                assertEquals(Integer.valueOf(4), db.orders.selectById(656736508564209669L).getStatus());
                assertEquals(10, db.stock());
                throw new IllegalStateException("模拟ACK确认丢失");
            }).doNothing().when(client).ack(message);
            RocketMqTimeoutConsumer worker = worker(new OrderTimeoutHandler(db.closeService));
            worker.consume(client);
            worker.consume(client);
            verify(client, times(2)).ack(message);
            assertEquals(10, db.stock());
            assertEquals(1, releaseCount(db, 656736508564209669L));
        }
    }

    @Test void earlyAndMissingOrderAreNotAcknowledged() throws Exception {
        try (StageTwoDatabase db = new StageTwoDatabase()) {
            create(db, 101, 60);
            for (long id : new long[]{101, 999}) {
                MessageView message = message(payload(id));
                SimpleConsumer client = client(message);
                worker(new OrderTimeoutHandler(db.closeService)).consume(client);
                verify(client, never()).ack(any());
            }
            assertEquals(9, db.stock());
        }
    }

    @Test void transactionFailureIsNotAcknowledgedAndCanRecover() throws Exception {
        try (StageTwoDatabase db = new StageTwoDatabase()) {
            create(db, 101, -2);
            db.jdbc.update("UPDATE tb_voucher_order SET expire_at=NULL WHERE id=101");
            MessageView message = message(payload(101));
            SimpleConsumer client = client(message);
            RocketMqTimeoutConsumer worker = worker(new OrderTimeoutHandler(db.closeService));
            worker.consume(client);
            verify(client, never()).ack(any());
            assertEquals(9, db.stock());
            db.jdbc.update("UPDATE tb_voucher_order SET expire_at=DATEADD('SECOND',-2,CURRENT_TIMESTAMP) WHERE id=101");
            worker.consume(client);
            verify(client).ack(message);
            assertEquals(10, db.stock());
        }
    }

    @Test void invalidPayloadAndTagNeverReachCloseOrAck() throws Exception {
        OrderCloseService close = mock(OrderCloseService.class);
        for (String body : new String[]{"{", "{}", payload(-1), payload(101).replace("ORDER_TIMEOUT_CHECK:101", "wrong"),
                payload(101).replace("\"101\"", "\"9999999999999999999\"")}) {
            MessageView message = message(body);
            SimpleConsumer client = client(message);
            worker(new OrderTimeoutHandler(close)).consume(client);
            verify(client, never()).ack(any());
        }
        MessageView wrongTag = message(payload(101));
        when(wrongTag.getTag()).thenReturn(Optional.of("WRONG"));
        SimpleConsumer client = client(wrongTag);
        worker(new OrderTimeoutHandler(close)).consume(client);
        verify(client, never()).ack(any());
        verifyNoInteractions(close);
    }

    @Test void paidOrOtherTerminalStateCanAck() {
        OrderCloseService close = mock(OrderCloseService.class);
        when(close.closeExpiredOrder(101L)).thenReturn(OrderCloseResult.NOT_UNPAID, OrderCloseResult.ALREADY_CLOSED);
        OrderTimeoutHandler handler = new OrderTimeoutHandler(close);
        assertTrue(handler.handle(payload(101)));
        assertTrue(handler.handle(payload(101)));
    }

    @Test void disabledDoesNotConnect() throws Exception {
        try (RocketMqTimeoutConsumer worker = worker(mock(OrderTimeoutHandler.class))) { worker.consumeOnce(); }
        OrderTimeoutConsumerProperties config = new OrderTimeoutConsumerProperties();
        config.validate();
        config.setInvisibleSeconds(0);
        assertThrows(IllegalArgumentException.class, config::validate);
    }
}
