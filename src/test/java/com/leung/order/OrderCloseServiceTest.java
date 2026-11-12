package com.leung.order;

import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.leung.dto.OrderCloseResult;
import com.leung.dto.mq.OrderCreatedMessage;
import com.leung.entity.OrderOutbox;
import com.leung.entity.OrderReservation;
import com.leung.entity.VoucherOrder;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.*;
import static org.junit.jupiter.api.Assertions.*;

/** 真实Spring事务与MBPlus验证关单原子性；不启动消息消费者或Redis归还任务。 */
class OrderCloseServiceTest {
    @Test void expiredOrderClosesAndRegistersExactlyOneReleaseWithDatabaseOwnership() throws Exception {
        try (StageTwoDatabase db = new StageTwoDatabase()) {
            long id = 656736508564209669L;
            create(db, id, -5);
            assertEquals(OrderCloseResult.CLOSED, db.closeService.closeExpiredOrder(id));
            VoucherOrder closed = db.orders.selectById(id);
            assertEquals(Integer.valueOf(4), closed.getStatus());
            assertNotNull(closed.getCancelTime());
            assertEquals(closed.getCancelTime(), closed.getUpdateTime());
            assertEquals(10, db.stock());
            assertEquals(OrderReservation.CREATED, db.reservations.selectById(id).getState());
            OrderOutbox release = release(db, id);
            assertEquals(OrderOutbox.REDIS_STOCK_RELEASE + ":" + id, release.getEventId());
            assertEquals(OrderOutbox.PENDING, release.getStatus());
            assertEquals(Integer.valueOf(0), release.getAttempts());
            assertEquals(closed.getCancelTime(), release.getNextRetryAt());
            assertNull(release.getDeliverAt());
            assertNull(release.getLeaseOwner());
            assertNull(release.getCompletedAt());
            JSONObject payload = JSONUtil.parseObj(release.getPayload());
            assertEquals(release.getEventId(), payload.getStr("eventId"));
            assertEquals(String.valueOf(id), payload.get("orderId"));
            assertEquals(String.valueOf(id), payload.get("userId"));
            assertEquals("1", payload.get("voucherId"));
            assertEquals(OrderCloseResult.ALREADY_CLOSED, db.closeService.closeExpiredOrder(id));
            assertEquals(10, db.stock());
            assertEquals(1, releaseCount(db, id));
            assertEquals(2, db.countOutbox(), "原到期检查事件和新归还任务都保留");
        }
    }

    @Test void futureDeadlineDoesNotCloseAndEqualityAllowsClose() throws Exception {
        try (StageTwoDatabase db = new StageTwoDatabase()) {
            create(db, 101, 60);
            assertEquals(OrderCloseResult.NOT_EXPIRED, db.closeService.closeExpiredOrder(101L));
            assertEquals(9, db.stock());
            assertEquals(0, releaseCount(db, 101));
            TransactionTemplate tx = new TransactionTemplate(db.context.getBean(DataSourceTransactionManager.class));
            // H2的CURRENT_TIMESTAMP在事务内固定，构造恰好等于截止时间，验证SQL使用<=。
            assertEquals(OrderCloseResult.CLOSED, tx.execute(status -> {
                db.jdbc.update("UPDATE tb_voucher_order SET expire_at=CURRENT_TIMESTAMP WHERE id=101");
                return db.closeService.closeExpiredOrder(101L);
            }));
            assertEquals(10, db.stock());
        }
    }

    @Test void paidRedeemedAndRefundStatesNeverClose() throws Exception {
        for (int state : new int[]{2, 3, 5, 6}) {
            try (StageTwoDatabase db = new StageTwoDatabase()) {
                create(db, 101, -5);
                db.jdbc.update("UPDATE tb_voucher_order SET status=? WHERE id=101", state);
                assertEquals(OrderCloseResult.NOT_UNPAID, db.closeService.closeExpiredOrder(101L));
                assertEquals(Integer.valueOf(state), db.orders.selectById(101L).getStatus());
                assertNull(db.orders.selectById(101L).getCancelTime());
                assertEquals(9, db.stock());
                assertEquals(0, releaseCount(db, 101));
            }
        }
    }

    @Test void missingOrderAndMissingDeadlineCannotProduceRelease() throws Exception {
        try (StageTwoDatabase db = new StageTwoDatabase()) {
            assertEquals(OrderCloseResult.NOT_FOUND, db.closeService.closeExpiredOrder(999L));
            assertThrows(IllegalArgumentException.class, () -> db.closeService.closeExpiredOrder(null));
            assertThrows(IllegalArgumentException.class, () -> db.closeService.closeExpiredOrder(0L));
            create(db, 101, -5);
            db.jdbc.update("UPDATE tb_voucher_order SET expire_at=NULL WHERE id=101");
            assertThrows(IllegalStateException.class, () -> db.closeService.closeExpiredOrder(101L));
            assertEquals(Integer.valueOf(1), db.orders.selectById(101L).getStatus());
            assertEquals(9, db.stock());
            assertEquals(0, releaseCount(db, 101));
        }
    }

    @Test void concurrentClosersRestoreStockAndRegisterEventOnlyOnce() throws Exception {
        try (StageTwoDatabase db = new StageTwoDatabase()) {
            create(db, 101, -5);
            ExecutorService pool = Executors.newFixedThreadPool(4);
            int closed = 0;
            try {
                List<Callable<OrderCloseResult>> jobs = new ArrayList<>();
                for (int i = 0; i < 12; i++) jobs.add(() -> db.closeService.closeExpiredOrder(101L));
                for (Future<OrderCloseResult> result : pool.invokeAll(jobs)) {
                    OrderCloseResult value = result.get(5, TimeUnit.SECONDS);
                    if (value == OrderCloseResult.CLOSED) closed++;
                    else assertEquals(OrderCloseResult.ALREADY_CLOSED, value);
                }
            } finally { pool.shutdownNow(); }
            assertEquals(1, closed);
            assertEquals(10, db.stock());
            assertEquals(1, releaseCount(db, 101));
        }
    }

    @Test void releaseEventInsertFailureRollsBackStateAndStockThenCanRetry() throws Exception {
        try (StageTwoDatabase db = new StageTwoDatabase()) {
            create(db, 101, -5);
            OrderOutbox orphan = new OrderOutbox();
            orphan.setEventId(OrderOutbox.REDIS_STOCK_RELEASE + ":101");
            orphan.setEventType(OrderOutbox.REDIS_STOCK_RELEASE);
            orphan.setOrderId(999L); orphan.setPayload("{}");
            db.outbox.insert(orphan);
            assertThrows(DuplicateKeyException.class, () -> db.closeService.closeExpiredOrder(101L));
            assertEquals(Integer.valueOf(1), db.orders.selectById(101L).getStatus());
            assertNull(db.orders.selectById(101L).getCancelTime());
            assertEquals(9, db.stock());
            assertEquals(0, releaseCount(db, 101));
            db.outbox.deleteById(orphan.getId());
            assertEquals(OrderCloseResult.CLOSED, db.closeService.closeExpiredOrder(101L));
            assertEquals(10, db.stock());
            assertEquals(1, releaseCount(db, 101));
        }
    }

    @Test void missingStockAndOuterFailureBothRollBackClosure() throws Exception {
        try (StageTwoDatabase db = new StageTwoDatabase()) {
            create(db, 101, -5);
            db.jdbc.update("DELETE FROM tb_seckill_voucher WHERE voucher_id=1");
            assertThrows(IllegalStateException.class, () -> db.closeService.closeExpiredOrder(101L));
            assertEquals(Integer.valueOf(1), db.orders.selectById(101L).getStatus());
            assertNull(db.orders.selectById(101L).getCancelTime());
            assertEquals(0, releaseCount(db, 101));
        }
        try (StageTwoDatabase db = new StageTwoDatabase()) {
            create(db, 101, -5);
            TransactionTemplate tx = new TransactionTemplate(db.context.getBean(DataSourceTransactionManager.class));
            assertThrows(IllegalStateException.class, () -> tx.execute(status -> {
                assertEquals(OrderCloseResult.CLOSED, db.closeService.closeExpiredOrder(101L));
                assertEquals(1, releaseCount(db, 101));
                throw new IllegalStateException("模拟提交前异常");
            }));
            assertEquals(Integer.valueOf(1), db.orders.selectById(101L).getStatus());
            assertNull(db.orders.selectById(101L).getCancelTime());
            assertEquals(9, db.stock());
            assertEquals(0, releaseCount(db, 101));
        }
    }

    @Test void conditionalPaymentAndCloseCannotBothTakeEffect() throws Exception {
        // 支付只用测试SQL模拟未来的状态条件，不实现支付接口、流水或回调。
        for (boolean expired : new boolean[]{true, false}) {
            try (StageTwoDatabase db = new StageTwoDatabase()) {
                create(db, 101, expired ? -5 : 60);
                ExecutorService pool = Executors.newFixedThreadPool(2);
                CountDownLatch start = new CountDownLatch(1);
                try {
                    Future<Integer> paid = pool.submit(() -> {
                        start.await();
                        return db.jdbc.update("UPDATE tb_voucher_order SET status=2,pay_time=CURRENT_TIMESTAMP"
                                + " WHERE id=101 AND status=1 AND expire_at>CURRENT_TIMESTAMP");
                    });
                    Future<OrderCloseResult> close = pool.submit(() -> { start.await(); return db.closeService.closeExpiredOrder(101L); });
                    start.countDown();
                    int payment = paid.get(5, TimeUnit.SECONDS);
                    OrderCloseResult result = close.get(5, TimeUnit.SECONDS);
                    if (expired) {
                        assertEquals(0, payment); assertEquals(OrderCloseResult.CLOSED, result);
                        assertEquals(Integer.valueOf(4), db.orders.selectById(101L).getStatus());
                        assertEquals(10, db.stock()); assertEquals(1, releaseCount(db, 101));
                    } else {
                        assertEquals(1, payment);
                        assertTrue(result == OrderCloseResult.NOT_EXPIRED || result == OrderCloseResult.NOT_UNPAID);
                        assertEquals(Integer.valueOf(2), db.orders.selectById(101L).getStatus());
                        assertEquals(9, db.stock()); assertEquals(0, releaseCount(db, 101));
                    }
                } finally { pool.shutdownNow(); }
            }
        }
    }

    private void create(StageTwoDatabase db, long id, int expireSeconds) {
        db.service.create(OrderCreatedMessage.builder().orderId(id).userId(id).voucherId(1L)
                .reservedAt(db.clock.millis()).createTime(db.clock.millis()).build());
        // 仅在隔离测试中调到期时间，避免真实等待十五分钟；服务代码不允许重置期限。
        db.jdbc.update("UPDATE tb_voucher_order SET expire_at=TIMESTAMPADD(SECOND,?,CURRENT_TIMESTAMP) WHERE id=?", expireSeconds, id);
    }

    private OrderOutbox release(StageTwoDatabase db, long id) {
        assertEquals(1, releaseCount(db, id));
        return db.outbox.selectOne(Wrappers.<OrderOutbox>lambdaQuery()
                .eq(OrderOutbox::getOrderId, id).eq(OrderOutbox::getEventType, OrderOutbox.REDIS_STOCK_RELEASE));
    }

    private int releaseCount(StageTwoDatabase db, long id) {
        return db.outbox.selectCount(Wrappers.<OrderOutbox>lambdaQuery()
                .eq(OrderOutbox::getOrderId, id).eq(OrderOutbox::getEventType, OrderOutbox.REDIS_STOCK_RELEASE));
    }
}
