package com.leung.order;

import com.leung.entity.OrderOutbox;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;

import static org.junit.jupiter.api.Assertions.*;

/** 验证真实 MyBatis-Plus 映射与数据库默认值；完整迁移语法另在 MySQL8.4 隔离库验收。 */
class OrderOutboxMappingTest {
    @Test void mapperPreservesEventDeadlineAndReadsDatabaseDefaults() throws Exception {
        try (StageTwoDatabase db = new StageTwoDatabase()) {
            LocalDateTime deliverAt = LocalDateTime.of(2026, 11, 7, 12, 15);
            OrderOutbox event = new OrderOutbox();
            event.setEventId("timeout:101");
            event.setEventType(OrderOutbox.ORDER_TIMEOUT_CHECK);
            event.setOrderId(101L);
            event.setPayload("{\"orderId\":\"101\"}");
            event.setDeliverAt(deliverAt);
            assertEquals(1, db.outbox.insert(event));
            assertNotNull(event.getId());
            OrderOutbox stored = db.outbox.selectById(event.getId());
            assertEquals(OrderOutbox.PENDING, stored.getStatus());
            assertEquals(Integer.valueOf(0), stored.getAttempts());
            assertEquals(deliverAt, stored.getDeliverAt());
            assertEquals(event.getPayload(), stored.getPayload());
            assertNotNull(stored.getNextRetryAt());
            assertNotNull(stored.getCreateTime());

            stored.setStatus(OrderOutbox.PROCESSING);
            stored.setAttempts(1);
            stored.setLeaseOwner("unique-claim-token");
            stored.setLeaseUntil(deliverAt.minusMinutes(10));
            assertEquals(1, db.outbox.updateById(stored));
            OrderOutbox leased = db.outbox.selectById(event.getId());
            assertEquals("unique-claim-token", leased.getLeaseOwner());
            assertEquals(stored.getLeaseUntil(), leased.getLeaseUntil());
            assertEquals(deliverAt, leased.getDeliverAt(), "任务状态改变不能延长消息目标时刻");
        }
    }
}
