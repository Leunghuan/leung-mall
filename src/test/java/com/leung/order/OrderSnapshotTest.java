package com.leung.order;

import com.leung.constant.OrderStatus;
import com.leung.dto.OrderResultDTO;
import com.leung.entity.OrderReservation;
import com.leung.entity.VoucherOrder;
import com.leung.service.OrderResultService;
import com.leung.service.RedisReservationStore;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import java.time.LocalDateTime;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** 快照必须跟订单同事务落库，历史查询只读原值，不读取当前券价补历史。 */
class OrderSnapshotTest {
    private com.leung.dto.mq.OrderCreatedMessage message(StageTwoDatabase db, long id) {
        return com.leung.dto.mq.OrderCreatedMessage.builder().orderId(id).userId(id).voucherId(1L)
                .reservedAt(db.clock.millis()).createTime(db.clock.millis()).build();
    }

    @Test void snapshotFreezesDatabaseAmountsShopTitleAndIndependentUseWindow() throws Exception {
        try (StageTwoDatabase db = new StageTwoDatabase()) {
            LocalDateTime begin = LocalDateTime.now(db.clock).plusDays(1).withNano(0), end = begin.plusDays(30);
            long cents = 3000000000L;
            db.jdbc.update("UPDATE tb_voucher SET pay_value=?,actual_value=?,use_begin_time=?,use_end_time=? WHERE id=1", cents, cents+1000, begin, end);
            db.service.create(message(db, 101));
            VoucherOrder original = db.orders.selectById(101L);
            assertTrue(original.hasCompleteSnapshot());
            assertEquals(Long.valueOf(cents), original.getPayAmount());
            assertEquals(Long.valueOf(cents+1000), original.getVoucherValue());
            assertEquals(Long.valueOf(1), original.getShopId());
            assertEquals("测试店铺", original.getShopName()); assertEquals("测试券", original.getVoucherTitle());
            assertEquals(begin, original.getUseBeginTime()); assertEquals(end, original.getUseEndTime());
            assertEquals(original.getCreateTime().plusMinutes(15), original.getExpireAt());
            db.jdbc.update("UPDATE tb_shop SET name='改名后的店铺' WHERE id=1");
            db.jdbc.update("UPDATE tb_voucher SET pay_value=100,title='新版券',use_end_time=? WHERE id=1", end.plusDays(1));
            db.clock.advance(60000); db.service.create(message(db, 101));
            OrderResultDTO queried = new OrderResultService(db.reservations, db.orders, mock(RedisReservationStore.class)).find(101L, 101L);
            assertTrue(queried.isSnapshotComplete()); assertEquals("未支付", queried.getOrderStatusName());
            assertEquals(original.getPayAmount(), queried.getPayAmount());
            assertEquals(original.getShopName(), queried.getShopName()); assertEquals(original.getVoucherTitle(), queried.getVoucherTitle());
            assertEquals(original.getUseEndTime(), queried.getUseEndTime());
            assertEquals(original.getExpireAt(), queried.getExpireAt()); assertEquals(9, db.stock());
        }
    }

    @Test void invalidCatalogRejectsAndKeepsPersistentReservationReleaseWithoutDeducting() throws Exception {
        for (String mutation : new String[]{
                "DELETE FROM tb_voucher WHERE id=1", "DELETE FROM tb_shop WHERE id=1",
                "UPDATE tb_voucher SET status=0 WHERE id=1", "UPDATE tb_voucher SET pay_value=0 WHERE id=1",
                "UPDATE tb_voucher SET actual_value=-1 WHERE id=1", "UPDATE tb_voucher SET use_end_time=NULL WHERE id=1",
                "UPDATE tb_voucher SET use_end_time=use_begin_time WHERE id=1",
                "UPDATE tb_voucher SET use_begin_time=DATEADD('DAY',-2,CURRENT_TIMESTAMP),use_end_time=DATEADD('DAY',-1,CURRENT_TIMESTAMP) WHERE id=1"}) {
            try (StageTwoDatabase db = new StageTwoDatabase()) {
                db.jdbc.update(mutation); db.service.create(message(db, 101));
                OrderReservation row = db.reservations.selectById(101L);
                assertEquals(OrderReservation.REJECTED, row.getState());
                assertEquals(OrderReservation.RELEASE_PENDING, row.getReleaseStatus());
                assertNotNull(row.getRejectReason()); assertEquals(10, db.stock());
                assertEquals(0, db.countOrders()); assertEquals(0, db.countOutbox());
            }
        }
    }

    @Test void expiryDuringStockWaitRestoresDatabaseDeductionAndRejects() throws Exception {
        try (StageTwoDatabase db = new StageTwoDatabase()) {
            LocalDateTime now = LocalDateTime.now(db.clock).withNano(0);
            db.jdbc.update("UPDATE tb_voucher SET use_begin_time=?,use_end_time=? WHERE id=1", now.minusMinutes(1), now.plusSeconds(1));
            doAnswer(call -> {
                int result = db.realStocks.update(call.getArgument(0), call.getArgument(1));
                db.clock.advance(2000); return result;
            }).when(db.stocks).update(isNull(), any(com.baomidou.mybatisplus.core.conditions.Wrapper.class));
            db.service.create(message(db, 101));
            assertEquals(10, db.stock()); assertEquals(0, db.countOrders());
            assertEquals(OrderReservation.REJECTED, db.reservations.selectById(101L).getState());
        }
    }

    @Test void rollbackRemovesEntireSnapshotAndLaterRetryReReadsCatalog() throws Exception {
        try (StageTwoDatabase db = new StageTwoDatabase()) {
            TransactionTemplate tx = new TransactionTemplate(db.context.getBean(DataSourceTransactionManager.class));
            assertThrows(IllegalStateException.class, () -> tx.execute(status -> {
                db.service.create(message(db, 101)); throw new IllegalStateException("模拟外层事务失败");
            }));
            assertNull(db.orders.selectById(101L)); assertNull(db.reservations.selectById(101L));
            assertEquals(10, db.stock()); assertEquals(0, db.countOutbox());
            db.jdbc.update("UPDATE tb_voucher SET pay_value=8000 WHERE id=1");
            db.service.create(message(db, 101));
            assertEquals(Long.valueOf(8000), db.orders.selectById(101L).getPayAmount());
        }
    }

    @Test void historicalOrderRemainsIncompleteAndExpiredSnapshotIsStillComplete() throws Exception {
        try (StageTwoDatabase db = new StageTwoDatabase()) {
            db.jdbc.update("INSERT INTO tb_voucher_order(id,user_id,voucher_id,status) VALUES(90,90,1,4)");
            OrderResultService query = new OrderResultService(db.reservations, db.orders, mock(RedisReservationStore.class));
            assertFalse(query.find(90L,90L).isSnapshotComplete()); assertNull(query.find(90L,90L).getPayAmount());
            db.service.create(message(db, 101));
            VoucherOrder order = db.orders.selectById(101L);
            order.setUseBeginTime(LocalDateTime.now().minusDays(2)); order.setUseEndTime(LocalDateTime.now().minusDays(1));
            assertTrue(order.hasCompleteSnapshot());
            order.setSnapshotVersion(null); assertFalse(order.hasCompleteSnapshot());
        }
    }

    @Test void stateCodesAndAllTransitionPairsAreExplicit() {
        int[][] edges = {{1,2},{1,4},{2,3},{2,5},{5,6},{5,2}};
        java.util.Set<String> allowed = new java.util.HashSet<>();
        for (int[] edge : edges) allowed.add(edge[0]+":"+edge[1]);
        for (OrderStatus from : OrderStatus.values()) for (OrderStatus to : OrderStatus.values()) {
            assertSame(from, OrderStatus.fromCode(from.getCode()));
            assertEquals(allowed.contains(from.getCode()+":"+to.getCode()), from.canTransitionTo(to));
            if (!from.canTransitionTo(to)) assertThrows(IllegalStateException.class, () -> from.requireTransitionTo(to));
        }
        assertThrows(IllegalArgumentException.class, () -> OrderStatus.fromCode(0));
        assertThrows(IllegalArgumentException.class, () -> OrderStatus.fromCode(null));
    }
}
