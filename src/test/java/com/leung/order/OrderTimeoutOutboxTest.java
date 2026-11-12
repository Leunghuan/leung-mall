package com.leung.order;

import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import com.leung.dto.mq.OrderCreatedMessage;
import com.leung.entity.OrderOutbox;
import com.leung.entity.OrderReservation;
import com.leung.entity.VoucherOrder;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.ZoneId;

import static org.junit.jupiter.api.Assertions.*;

/** 通过真实Spring事务代理和MyBatis-Plus，验证订单与事件一起提交、一起回滚。 */
class OrderTimeoutOutboxTest {
    @Test void newOrderStoresStableEventAndDuplicateKeepsOriginalPayloadAndDeadline() throws Exception {
        try (StageTwoDatabase db = new StageTwoDatabase()) {
            // 使用超过JavaScript安全整数范围的实际量级订单号，验证JSON按字符串保存。
            long id = 656736508564209669L;
            OrderCreatedMessage msg = message(db, id);
            db.service.register(msg);
            db.clock.advance(120000);
            db.service.create(msg);
            VoucherOrder order = db.orders.selectById(id);
            OrderOutbox event = onlyEvent(db);
            String eventId = OrderOutbox.ORDER_TIMEOUT_CHECK + ":" + id;
            assertEquals(eventId, event.getEventId());
            assertEquals(OrderOutbox.ORDER_TIMEOUT_CHECK, event.getEventType());
            assertEquals(Long.valueOf(id), event.getOrderId());
            assertEquals(OrderOutbox.PENDING, event.getStatus());
            assertEquals(Integer.valueOf(0), event.getAttempts());
            assertEquals(order.getExpireAt(), event.getDeliverAt());
            assertEquals(order.getCreateTime(), event.getNextRetryAt());
            assertTrue(event.getNextRetryAt().isBefore(event.getDeliverAt()));
            assertNull(event.getLeaseOwner());
            assertNull(event.getLeaseUntil());
            assertNull(event.getCompletedAt());
            JSONObject body = JSONUtil.parseObj(event.getPayload());
            assertEquals(eventId, body.getStr("eventId"));
            assertTrue(body.get("orderId") instanceof String);
            assertEquals(String.valueOf(id), body.getStr("orderId"));
            assertEquals(Long.valueOf(order.getExpireAt().atZone(ZoneId.of("Asia/Shanghai"))
                    .toInstant().toEpochMilli()), body.getLong("expireAt"));

            db.clock.advance(60000);
            db.service.create(msg);
            OrderOutbox repeated = onlyEvent(db);
            assertEquals(event.getId(), repeated.getId());
            assertEquals(event.getPayload(), repeated.getPayload());
            assertEquals(event.getDeliverAt(), repeated.getDeliverAt());
            assertEquals(event.getNextRetryAt(), repeated.getNextRetryAt());
            assertEquals(1, db.countOrders());
            assertEquals(9, db.stock());
        }
    }

    @Test void outboxInsertFailureRollsBackCreationAndCanRetryAfterCauseIsRemoved() throws Exception {
        try (StageTwoDatabase db = new StageTwoDatabase()) {
            OrderCreatedMessage msg = message(db, 101);
            db.service.register(msg);
            // 构造孤立的冲突事件，迫使正式INSERT触发真实数据库唯一键异常。
            // 不能把这个异常忽略后让订单单独提交，也不能误判为同用户已购买。
            OrderOutbox orphan = new OrderOutbox();
            orphan.setEventId(OrderOutbox.ORDER_TIMEOUT_CHECK + ":101");
            orphan.setEventType(OrderOutbox.ORDER_TIMEOUT_CHECK);
            orphan.setOrderId(999L);
            orphan.setPayload("{}");
            db.outbox.insert(orphan);
            assertThrows(DuplicateKeyException.class, () -> db.service.create(msg));
            assertEquals(0, db.countOrders());
            assertEquals(10, db.stock());
            assertEquals(0, consumeCount(db));
            assertEquals(OrderReservation.PENDING, db.reservations.selectById(101L).getState());
            assertEquals(1, db.countOutbox(), "事务前已有的冲突事件保留，没有新增事件");
            assertFalse(db.service.resolveDuplicate(msg), "没有真实订单时必须继续报告失败");

            db.outbox.deleteById(orphan.getId());
            db.service.create(msg);
            assertEquals(1, db.countOrders());
            assertEquals(1, db.countOutbox());
            assertEquals(1, consumeCount(db));
            assertEquals(9, db.stock());
            assertEquals(OrderReservation.CREATED, db.reservations.selectById(101L).getState());
        }
    }

    @Test void outerTransactionRollbackAlsoRemovesEventAndRestoresCreatedState() throws Exception {
        try (StageTwoDatabase db = new StageTwoDatabase()) {
            OrderCreatedMessage msg = message(db, 101);
            db.service.register(msg);
            TransactionTemplate tx = new TransactionTemplate(db.context.getBean(DataSourceTransactionManager.class));
            assertThrows(IllegalStateException.class, () -> tx.execute(status -> {
                // create使用REQUIRED加入当前事务，此时订单、事件、消费记录和CREATED均已写入。
                db.service.create(msg);
                assertEquals(1, db.countOutbox());
                assertEquals(OrderReservation.CREATED, db.reservations.selectById(101L).getState());
                throw new IllegalStateException("模拟提交前的后续异常");
            }));
            assertEquals(0, db.countOrders());
            assertEquals(0, db.countOutbox());
            assertEquals(0, consumeCount(db));
            assertEquals(10, db.stock());
            assertEquals(OrderReservation.PENDING, db.reservations.selectById(101L).getState());
        }
    }

    @Test void insufficientDatabaseStockDoesNotCreateTimeoutEvent() throws Exception {
        try (StageTwoDatabase db = new StageTwoDatabase()) {
            db.jdbc.update("UPDATE tb_seckill_voucher SET stock=0 WHERE voucher_id=1");
            db.service.create(message(db, 101));
            assertEquals(OrderReservation.REJECTED, db.reservations.selectById(101L).getState());
            assertEquals(0, db.countOrders());
            assertEquals(0, db.countOutbox());
        }
    }

    private OrderCreatedMessage message(StageTwoDatabase db, long id) {
        return OrderCreatedMessage.builder().orderId(id).userId(1L).voucherId(1L)
                .reservedAt(db.clock.millis()).createTime(db.clock.millis()).build();
    }

    private OrderOutbox onlyEvent(StageTwoDatabase db) {
        assertEquals(1, db.countOutbox());
        return db.outbox.selectOne(null);
    }

    private int consumeCount(StageTwoDatabase db) {
        return db.jdbc.queryForObject("SELECT COUNT(*) FROM tb_mq_consume_log", Integer.class);
    }
}
