package com.leung.order;

import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.leung.dto.mq.OrderCreatedMessage;
import com.leung.entity.OrderReservation;
import com.leung.entity.SeckillVoucher;
import com.leung.service.ReservationMessages;
import org.junit.jupiter.api.Test;
import org.springframework.aop.support.AopUtils;
import org.springframework.dao.DuplicateKeyException;

import java.util.ArrayList;
import java.util.List;
import java.time.LocalDateTime;
import java.util.concurrent.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.doAnswer;

class OrderReservationServiceTest {
    @Test void paymentDeadlineStartsAtCreationAndDuplicateDoesNotExtendIt() throws Exception {
        try (StageTwoDatabase db = new StageTwoDatabase()) {
            OrderCreatedMessage msg = message(db, 101, 1);
            db.service.register(msg);
            // 模拟预占后排队两分钟，付款期限仍应从真正建单的时刻起算。
            db.clock.advance(120000);
            LocalDateTime createdAt = LocalDateTime.now(db.clock).withNano(0);
            db.service.create(msg);
            assertEquals(createdAt, db.orders.selectById(101L).getCreateTime());
            assertEquals(createdAt.plusMinutes(15), db.orders.selectById(101L).getExpireAt());
            db.clock.advance(60000);
            db.service.create(msg);
            assertEquals(createdAt.plusMinutes(15), db.orders.selectById(101L).getExpireAt());
            assertEquals(1, db.countOrders());
            assertEquals(9, db.stock());
            assertEquals(1, db.countOutbox());
        }
    }

    private OrderCreatedMessage message(StageTwoDatabase db, long id, long user) {
        return OrderCreatedMessage.builder().orderId(id).userId(user).voucherId(1L)
                .reservedAt(db.clock.millis()).createTime(db.clock.millis()).build();
    }

    @Test void sameOrderAndConcurrentDuplicatesDeductOnlyOnce() throws Exception {
        try (StageTwoDatabase db = new StageTwoDatabase()) {
            assertTrue(AopUtils.isAopProxy(db.service));
            OrderCreatedMessage msg = message(db, 101, 1);
            ExecutorService pool = Executors.newFixedThreadPool(4);
            try {
                List<Callable<Void>> jobs = new ArrayList<>();
                for (int i = 0; i < 12; i++) jobs.add(() -> { db.service.create(msg); return null; });
                for (Future<Void> result : pool.invokeAll(jobs)) result.get(10, TimeUnit.SECONDS);
            } finally { pool.shutdownNow(); }
            assertEquals(1, db.countOrders());
            assertEquals(9, db.stock());
            assertEquals(OrderReservation.CREATED, db.reservations.selectById(101L).getState());
            assertEquals(Integer.valueOf(1), db.jdbc.queryForObject("SELECT COUNT(*) FROM tb_mq_consume_log", Integer.class));
            assertEquals(1, db.countOutbox(), "并发重复建单只能登记一条到期检查事件");
        }
    }

    @Test void businessConflictPersistsRejectedAndReleaseTaskWithoutDeductingAgain() throws Exception {
        try (StageTwoDatabase db = new StageTwoDatabase()) {
            db.service.create(message(db, 101, 1));
            db.service.create(message(db, 102, 1));
            OrderReservation rejected = db.reservations.selectById(102L);
            assertEquals(OrderReservation.REJECTED, rejected.getState());
            assertEquals(OrderReservation.RELEASE_PENDING, rejected.getReleaseStatus());
            assertTrue(rejected.getRejectReason().contains("101"));
            assertEquals(9, db.stock());
            assertEquals(1, db.countOrders());
            db.service.create(message(db, 102, 1));
            assertEquals(9, db.stock());
            assertEquals(1, db.countOutbox(), "购买冲突的第二张订单不能登记到期检查事件");
        }
    }

    @Test void replayPreservesFirstTimeAndStopsAtTerminalDeadline() throws Exception {
        try (StageTwoDatabase db = new StageTwoDatabase()) {
            OrderCreatedMessage msg = message(db, 101, 1);
            db.service.register(msg);
            assertNull(db.service.claimReplay(msg));
            db.clock.advance(120000);
            OrderCreatedMessage replay = db.service.claimReplay(msg);
            assertNotNull(replay);
            assertEquals(msg.getReservedAt(), replay.getReservedAt());
            assertNull(db.service.claimReplay(msg), "补发有独立间隔，不能每次扫描立即重投");
            db.clock.advance(30000);
            assertNotNull(db.service.claimReplay(msg));
            db.clock.advance(450000);
            assertNull(db.service.claimReplay(msg));
            assertEquals(OrderReservation.REJECTED, db.reservations.selectById(101L).getState());
            // 即使迟到消息篡改了首次时间，ensure 也不能覆盖持久终态或时间。
            OrderCreatedMessage late = message(db, 101, 1);
            db.service.create(late);
            assertEquals(msg.getReservedAt(), db.reservations.selectById(101L).getReservedAt());
            assertEquals(0, db.countOrders());
            assertEquals(10, db.stock());
            assertEquals(0, db.countOutbox(), "未创建的终止预占不能生成到期检查事件");
        }
    }

    @Test void missingReservationCanBeRejectedByReconcileBeforeLateConsumer() throws Exception {
        try (StageTwoDatabase db = new StageTwoDatabase()) {
            OrderCreatedMessage msg = message(db, 101, 1);
            db.clock.advance(600000);
            assertNull(db.service.claimReplay(msg));
            db.service.create(msg);
            assertEquals(OrderReservation.REJECTED, db.reservations.selectById(101L).getState());
            assertEquals(0, db.countOrders());
        }
    }

    @Test void failureAfterStockAndOrderInsertRollsBackWholeTransaction() throws Exception {
        try (StageTwoDatabase db = new StageTwoDatabase()) {
            OrderCreatedMessage msg = message(db, 101, 1);
            db.service.register(msg);
            // 模拟历史孤立消费记录：异常不能被笼统地认定为订单已成功。
            db.jdbc.update("INSERT INTO tb_mq_consume_log(msg_id,topic) VALUES('101','order.created')");
            assertThrows(DuplicateKeyException.class, () -> db.service.create(msg));
            assertFalse(db.service.resolveDuplicate(msg));
            assertEquals(10, db.stock());
            assertEquals(0, db.countOrders());
            assertEquals(OrderReservation.PENDING, db.reservations.selectById(101L).getState());
            assertEquals(0, db.countOutbox(), "事件已插入后消费记录失败，事件也必须回滚");
        }
    }

    @Test void creationHoldingRowLockWinsAgainstLaterTimeoutCheck() throws Exception {
        try (StageTwoDatabase db = new StageTwoDatabase()) {
            OrderCreatedMessage msg = message(db, 101, 1);
            CountDownLatch stockDeducted = new CountDownLatch(1);
            CountDownLatch finishCreate = new CountDownLatch(1);
            doAnswer(call -> {
                int count = db.realStocks.update((SeckillVoucher) call.getArgument(0), (Wrapper<SeckillVoucher>) call.getArgument(1));
                stockDeducted.countDown();
                if (!finishCreate.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("测试暂停超时");
                return count;
            }).when(db.stocks).update(isNull(), any(Wrapper.class));
            ExecutorService pool = Executors.newFixedThreadPool(2);
            try {
                Future<?> create = pool.submit(() -> db.service.create(msg));
                assertTrue(stockDeducted.await(5, TimeUnit.SECONDS));
                db.clock.advance(600000);
                Future<OrderCreatedMessage> reconcile = pool.submit(() -> db.service.claimReplay(msg));
                // 终止不能绕过同一预占行锁，在建单事务提交前必须等待。
                assertThrows(TimeoutException.class, () -> reconcile.get(150, TimeUnit.MILLISECONDS));
                finishCreate.countDown();
                create.get(5, TimeUnit.SECONDS);
                assertNull(reconcile.get(5, TimeUnit.SECONDS));
            } finally { finishCreate.countDown(); pool.shutdownNow(); }
            assertEquals(OrderReservation.CREATED, db.reservations.selectById(101L).getState());
            assertEquals(OrderReservation.RELEASE_NONE, db.reservations.selectById(101L).getReleaseStatus());
            assertEquals(1, db.countOrders());
            assertEquals(9, db.stock());
        }
    }

    @Test void ownershipMismatchCannotOverwriteExistingReservation() throws Exception {
        try (StageTwoDatabase db = new StageTwoDatabase()) {
            db.service.register(message(db, 101, 1));
            assertThrows(IllegalArgumentException.class, () -> db.service.create(message(db, 101, 2)));
            assertEquals(Long.valueOf(1), db.reservations.selectById(101L).getUserId());
        }
    }

    @Test void releaseFailuresRemainDiscoverableAndCanFinishIdempotently() throws Exception {
        try (StageTwoDatabase db = new StageTwoDatabase()) {
            OrderCreatedMessage msg = message(db, 101, 1);
            db.clock.advance(600000);
            db.service.register(msg);
            OrderReservation row = db.reservations.selectById(101L);
            db.service.releaseFailed(row, new IllegalStateException("Redis 暂不可用"));
            assertTrue(db.service.releasesAfter(0, 50).isEmpty());
            db.clock.advance(2000);
            assertEquals(1, db.service.releasesAfter(0, 50).size());
            db.service.released(101L);
            db.service.released(101L);
            assertTrue(db.service.releasesAfter(0, 50).isEmpty());
        }
    }
}
