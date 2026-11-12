package com.leung.order;

import com.leung.config.OrderTimeoutScanProperties;
import com.leung.service.OrderCloseService;
import com.leung.service.OrderTimeoutHandler;
import com.leung.task.OrderTimeoutTask;
import com.leung.mapper.VoucherOrderMapper;
import org.junit.jupiter.api.Test;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 验证游标分页与RocketMQ处理器、扫描对同一订单的竞争；业务走真实Mapper与Spring事务。 */
class UnifiedCloseEntryTest {
    static OrderTimeoutTask scan(StageTwoDatabase db) {
        return new OrderTimeoutTask(db.orders, db.closeService, mock(RedissonClient.class), new OrderTimeoutScanProperties());
    }

    @Test void cursorWalksBeyond500DespiteStateChangesFailuresAndEqualDeadlines() throws Exception {
        try (StageTwoDatabase db = new StageTwoDatabase()) {
            db.jdbc.update("UPDATE tb_seckill_voucher SET stock=0 WHERE voucher_id=1");
            List<Object[]> rows = new ArrayList<>();
            LocalDateTime base = LocalDateTime.now().minusHours(1).withNano(0);
            for (long id = 1; id <= 1201; id++) rows.add(new Object[]{id, id, id == 1 ? 999 : 1, base, base.plusSeconds(id % 3)});
            db.jdbc.batchUpdate("INSERT INTO tb_voucher_order(id,user_id,voucher_id,status,create_time,expire_at) VALUES(?,?,?,1,?,?)", rows);
            db.jdbc.update("INSERT INTO tb_voucher_order(id,user_id,voucher_id,status,expire_at) VALUES(1300,1300,1,1,?)", base.plusDays(1));
            db.jdbc.update("INSERT INTO tb_voucher_order(id,user_id,voucher_id,status) VALUES(1301,1301,1,1)");
            VoucherOrderMapper mapper = mock(VoucherOrderMapper.class, org.mockito.AdditionalAnswers.delegatesTo(db.orders));
            // 模拟查出候选后支付成功；扫描仍必须交给关单事务重新校验。
            doAnswer(call -> {
                List<com.leung.entity.VoucherOrder> page = db.orders.expiredPage(call.getArgument(0), call.getArgument(1), call.getArgument(2), call.getArgument(3));
                db.jdbc.update("UPDATE tb_voucher_order SET status=2 WHERE id=3");
                return page;
            }).when(mapper).expiredPage(any(), any(), any(), eq(500));
            OrderTimeoutTask scanner = new OrderTimeoutTask(mapper, db.closeService, mock(RedissonClient.class), new OrderTimeoutScanProperties());
            assertEquals(1201, scanner.scanDueOrders());
            verify(mapper, times(3)).expiredPage(any(), any(), any(), eq(500));
            assertEquals(1199, db.stock());
            assertEquals(Integer.valueOf(1), db.orders.selectById(1L).getStatus());
            assertEquals(Integer.valueOf(2), db.orders.selectById(3L).getStatus());
            assertEquals(Integer.valueOf(1), db.orders.selectById(1300L).getStatus());
            assertEquals(Integer.valueOf(1), db.orders.selectById(1301L).getStatus());
            db.jdbc.update("UPDATE tb_voucher_order SET voucher_id=1 WHERE id=1");
            assertEquals(1, scanner.scanDueOrders());
            assertEquals(1200, db.stock());
        }
    }

    @Test void rocketAndScanCompeteAndReturnStockOnlyOnce() throws Exception {
        try (StageTwoDatabase db = new StageTwoDatabase()) {
            OrderTimeoutConsumerTest.create(db, 101, -2);
            ExecutorService pool = Executors.newFixedThreadPool(6);
            CountDownLatch go = new CountDownLatch(1);
            List<Future<?>> done = new ArrayList<>();
            try {
                for (int i = 0; i < 12; i++) {
                    final int entry = i % 2;
                    done.add(pool.submit(() -> {
                        go.await();
                        if (entry == 0) new OrderTimeoutHandler(db.closeService).handle(OrderTimeoutConsumerTest.payload(101));
                        else scan(db).scanDueOrders();
                        return null;
                    }));
                }
                go.countDown();
                for (Future<?> future : done) future.get(15, TimeUnit.SECONDS);
                assertEquals(10, db.stock());
                assertEquals(1, OrderTimeoutConsumerTest.releaseCount(db, 101));
            } finally { pool.shutdownNow(); }
        }
    }

    @Test void unavailableScanLockSkipsAndFailureStillReleasesHeldLock() {
        VoucherOrderMapper orders = mock(VoucherOrderMapper.class);
        RedissonClient redisson = mock(RedissonClient.class);
        RLock lock = mock(RLock.class); when(redisson.getLock(anyString())).thenReturn(lock);
        OrderTimeoutTask scanner = new OrderTimeoutTask(orders, mock(OrderCloseService.class), redisson, new OrderTimeoutScanProperties());
        scanner.scanTimeoutOrders(); verifyNoInteractions(orders);
        when(lock.tryLock()).thenReturn(true); when(lock.isHeldByCurrentThread()).thenReturn(true);
        when(orders.databaseNow()).thenThrow(new IllegalStateException("模拟数据库暂不可用"));
        scanner.scanTimeoutOrders(); verify(lock).unlock();
    }
}
