package com.leung.order;

import cn.hutool.json.JSONUtil;
import com.leung.dto.mq.OrderTimeoutCheckMessage;
import com.leung.entity.OrderOutbox;
import com.leung.mq.RocketMqTimeoutPublisher;
import com.leung.service.OrderOutboxService;
import com.leung.task.OrderOutboxRelay;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/** 真实Mapper和事务验证租约；网络发送替身只用于准确制造确认与结果回写之间的窗口。 */
class OrderOutboxRelayTest {
    static OrderOutbox event(long orderId) {
        LocalDateTime target = LocalDateTime.now(ZoneId.of("Asia/Shanghai")).withNano(0).plusMinutes(15);
        OrderOutbox event = new OrderOutbox();
        event.setEventId(OrderOutbox.ORDER_TIMEOUT_CHECK + ":" + orderId);
        event.setEventType(OrderOutbox.ORDER_TIMEOUT_CHECK);
        event.setOrderId(orderId);
        event.setDeliverAt(target);
        event.setNextRetryAt(LocalDateTime.of(2000, 1, 1, 0, 0));
        event.setPayload(JSONUtil.toJsonStr(new OrderTimeoutCheckMessage(event.getEventId(), String.valueOf(orderId),
                target.atZone(ZoneId.of("Asia/Shanghai")).toInstant().toEpochMilli())));
        return event;
    }

    @Test void concurrentClaimHasOnlyOneOwnerAndExpiredOwnerCannotUpdate() throws Exception {
        try (StageTwoDatabase db = new StageTwoDatabase()) {
            OrderOutbox event = event(101); db.outbox.insert(event);
            ExecutorService pool = Executors.newFixedThreadPool(4);
            List<OrderOutbox> winners = new ArrayList<>();
            try {
                List<Callable<OrderOutbox>> jobs = new ArrayList<>();
                for (int i = 0; i < 12; i++) jobs.add(() -> db.outboxService.claim(event.getId()));
                for (Future<OrderOutbox> result : pool.invokeAll(jobs)) {
                    OrderOutbox claimed = result.get(5, TimeUnit.SECONDS);
                    if (claimed != null) winners.add(claimed);
                }
            } finally { pool.shutdownNow(); }
            assertEquals(1, winners.size());
            OrderOutbox old = winners.get(0);
            assertEquals(Integer.valueOf(1), old.getAttempts());
            assertFalse(db.outboxService.candidates().contains(event.getId()));
            expire(db, event.getId());
            assertFalse(db.outboxService.succeed(old), "租约已过，即使还未被认领也不能回写成功");
            OrderOutbox newer = db.outboxService.claim(event.getId());
            assertNotNull(newer);
            assertNotEquals(old.getLeaseOwner(), newer.getLeaseOwner());
            assertFalse(db.outboxService.failed(old, new RuntimeException("旧线程")));
            assertFalse(db.outboxService.succeed(old));
            assertTrue(db.outboxService.succeed(newer));
            assertEquals(OrderOutbox.SUCCEEDED, db.outbox.selectById(event.getId()).getStatus());
        }
    }

    @Test void confirmationRunsOutsideTransactionAndPrecedesSuccess() throws Exception {
        try (StageTwoDatabase db = new StageTwoDatabase()) {
            db.outboxProperties.setEnabled(true);
            OrderOutbox event = event(101); db.outbox.insert(event);
            RocketMqTimeoutPublisher publisher = mock(RocketMqTimeoutPublisher.class);
            when(publisher.send(any())).thenAnswer(call -> {
                assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
                assertEquals(OrderOutbox.PROCESSING, db.outbox.selectById(event.getId()).getStatus());
                return "broker-confirmed-id";
            });
            new OrderOutboxRelay(db.outboxService, publisher, db.outboxProperties).relayOnce();
            OrderOutbox done = db.outbox.selectById(event.getId());
            assertEquals(OrderOutbox.SUCCEEDED, done.getStatus());
            assertNotNull(done.getCompletedAt());
            assertNull(done.getLeaseOwner());
            assertNull(done.getLeaseUntil());
        }
    }

    @Test void networkFailureBacksOffWithoutMovingDeadlineAndEventuallyBecomesFailed() throws Exception {
        try (StageTwoDatabase db = new StageTwoDatabase()) {
            db.outboxProperties.setEnabled(true);
            db.outboxProperties.setMaxAttempts(2);
            db.outboxProperties.setRetryInitialSeconds(30);
            OrderOutbox event = event(101); db.outbox.insert(event);
            RocketMqTimeoutPublisher publisher = mock(RocketMqTimeoutPublisher.class);
            when(publisher.send(any())).thenThrow(new IllegalStateException("模拟连接中断"));
            OrderOutboxRelay relay = new OrderOutboxRelay(db.outboxService, publisher, db.outboxProperties);
            relay.relayOnce();
            OrderOutbox retry = db.outbox.selectById(event.getId());
            assertEquals(OrderOutbox.PENDING, retry.getStatus());
            assertEquals(Integer.valueOf(1), retry.getAttempts());
            assertEquals(event.getDeliverAt(), retry.getDeliverAt());
            assertNull(retry.getCompletedAt());
            assertTrue(db.outboxService.candidates().isEmpty());
            relay.relayOnce(); verify(publisher, times(1)).send(any());
            due(db, event.getId()); relay.relayOnce();
            assertEquals(OrderOutbox.FAILED, db.outbox.selectById(event.getId()).getStatus());
            relay.relayOnce(); verify(publisher, times(2)).send(any());
        }
    }

    @Test void confirmationThenDatabaseFailureIsRecoveredByLeaseAndMayResend() throws Exception {
        try (StageTwoDatabase db = new StageTwoDatabase()) {
            db.outboxProperties.setEnabled(true);
            OrderOutbox event = event(101); db.outbox.insert(event);
            RocketMqTimeoutPublisher publisher = mock(RocketMqTimeoutPublisher.class);
            when(publisher.send(any())).thenReturn("confirmed");
            OrderOutboxService failing = mock(OrderOutboxService.class, delegatesTo(db.outboxService));
            doThrow(new DataAccessResourceFailureException("模拟确认后数据库不可用")).when(failing).succeed(any());
            new OrderOutboxRelay(failing, publisher, db.outboxProperties).relayOnce();
            assertEquals(OrderOutbox.PROCESSING, db.outbox.selectById(event.getId()).getStatus());
            expire(db, event.getId());
            new OrderOutboxRelay(db.outboxService, publisher, db.outboxProperties).relayOnce();
            OrderOutbox done = db.outbox.selectById(event.getId());
            assertEquals(OrderOutbox.SUCCEEDED, done.getStatus());
            assertEquals(Integer.valueOf(2), done.getAttempts());
            assertEquals(event.getDeliverAt(), done.getDeliverAt());
            verify(publisher, times(2)).send(any());
        }
    }

    @Test void exhaustedCrashAndMalformedEventAreRetainedAsFailed() throws Exception {
        try (StageTwoDatabase db = new StageTwoDatabase()) {
            db.outboxProperties.setEnabled(true);
            db.outboxProperties.setMaxAttempts(1);
            OrderOutbox event = event(101); db.outbox.insert(event);
            assertNotNull(db.outboxService.claim(event.getId()));
            expire(db, event.getId());
            RocketMqTimeoutPublisher publisher = mock(RocketMqTimeoutPublisher.class);
            OrderOutboxRelay relay = new OrderOutboxRelay(db.outboxService, publisher, db.outboxProperties);
            relay.relayOnce();
            assertEquals(OrderOutbox.FAILED, db.outbox.selectById(event.getId()).getStatus());
            verifyNoInteractions(publisher);
            OrderOutbox bad = event(102); db.outbox.insert(bad);
            when(publisher.send(any())).thenThrow(new IllegalArgumentException("身份不匹配"));
            relay.relayOnce();
            assertEquals(OrderOutbox.FAILED, db.outbox.selectById(bad.getId()).getStatus());
        }
    }

    @Test void disabledRelayAndOtherEventTypeAreNotProcessed() throws Exception {
        try (StageTwoDatabase db = new StageTwoDatabase()) {
            OrderOutbox event = event(101); db.outbox.insert(event);
            RocketMqTimeoutPublisher publisher = mock(RocketMqTimeoutPublisher.class);
            new OrderOutboxRelay(db.outboxService, publisher, db.outboxProperties).relayOnce();
            verifyNoInteractions(publisher);
            OrderOutbox release = event(102); release.setEventType(OrderOutbox.REDIS_STOCK_RELEASE);
            db.outbox.insert(release);
            assertEquals(java.util.Collections.singletonList(event.getId()), db.outboxService.candidates());
            assertNull(db.outboxService.claim(release.getId()));
        }
    }

    @Test void releaseLeaseCannotBeClaimedOrExhaustedByTimeoutWorker() throws Exception {
        try (StageTwoDatabase db = new StageTwoDatabase()) {
            OrderOutbox release = event(101); release.setEventType(OrderOutbox.REDIS_STOCK_RELEASE);
            db.outbox.insert(release);
            OrderOutbox old = db.outboxService.claim(release.getId(), OrderOutbox.REDIS_STOCK_RELEASE);
            assertNotNull(old);
            expire(db, release.getId());
            assertNull(db.outboxService.claim(release.getId()));
            OrderOutbox current = db.outboxService.claim(release.getId(), OrderOutbox.REDIS_STOCK_RELEASE);
            assertNotNull(current);
            assertFalse(db.outboxService.succeed(old));
            assertTrue(db.outboxService.succeed(current));
        }
    }

    private void expire(StageTwoDatabase db, Long id) {
        db.jdbc.update("UPDATE tb_order_outbox SET lease_until=TIMESTAMPADD(SECOND,-1,CURRENT_TIMESTAMP) WHERE id=?", id);
    }
    private void due(StageTwoDatabase db, Long id) {
        db.jdbc.update("UPDATE tb_order_outbox SET next_retry_at=TIMESTAMPADD(SECOND,-1,CURRENT_TIMESTAMP) WHERE id=?", id);
    }
}
