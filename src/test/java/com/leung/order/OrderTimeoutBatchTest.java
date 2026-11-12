package com.leung.order;

import com.leung.config.OrderOutboxProperties;
import com.leung.config.OrderTimeoutConsumerProperties;
import com.leung.mq.RocketMqTimeoutConsumer;
import com.leung.service.OrderTimeoutHandler;
import org.apache.rocketmq.client.apis.consumer.SimpleConsumer;
import org.apache.rocketmq.client.apis.message.MessageView;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 用可控并发屏障验证背压、事务隔离和停机，不以机器速度推断线程数。 */
class OrderTimeoutBatchTest {
    @Test void eightMessagesUseFourThreadsAndOneFailureDoesNotRollBackOthers() throws Exception {
        try (StageTwoDatabase db = new StageTwoDatabase()) {
            List<MessageView> batch = new ArrayList<>();
            for (long id = 101; id <= 108; id++) {
                OrderTimeoutConsumerTest.create(db, id, -2);
                batch.add(OrderTimeoutConsumerTest.message(OrderTimeoutConsumerTest.payload(id)));
            }
            db.jdbc.update("UPDATE tb_voucher_order SET expire_at=NULL WHERE id=104");
            CountDownLatch entered = new CountDownLatch(4), release = new CountDownLatch(1);
            AtomicInteger active = new AtomicInteger(), peak = new AtomicInteger();
            Set<String> threads = ConcurrentHashMap.newKeySet();
            OrderTimeoutHandler real = new OrderTimeoutHandler(db.closeService);
            OrderTimeoutHandler handler = mock(OrderTimeoutHandler.class);
            when(handler.handle(anyString())).thenAnswer(call -> {
                threads.add(Thread.currentThread().getName());
                int now = active.incrementAndGet(); peak.accumulateAndGet(now, Math::max);
                entered.countDown();
                try { assertTrue(release.await(10, TimeUnit.SECONDS)); return real.handle(call.getArgument(0)); }
                finally { active.decrementAndGet(); }
            });
            SimpleConsumer client = mock(SimpleConsumer.class);
            when(client.receive(8, Duration.ofSeconds(30))).thenReturn(batch);
            doAnswer(call -> {
                assertFalse(TransactionSynchronizationManager.isActualTransactionActive(), "ACK必须在本条事务提交后");
                return null;
            }).when(client).ack(any());
            ExecutorService caller = Executors.newSingleThreadExecutor();
            try (RocketMqTimeoutConsumer worker = new RocketMqTimeoutConsumer(new OrderOutboxProperties(),
                    new OrderTimeoutConsumerProperties(), handler)) {
                Future<Integer> done = caller.submit(() -> worker.consume(client));
                try {
                    assertTrue(entered.await(10, TimeUnit.SECONDS));
                    assertEquals(4, active.get());
                    assertFalse(done.isDone(), "整批完成前不能结束本轮");
                    verify(client).receive(8, Duration.ofSeconds(30));
                    verify(client, never()).ack(any());
                } finally { release.countDown(); }
                assertEquals(8, done.get(15, TimeUnit.SECONDS).intValue());
                assertEquals(4, peak.get()); assertEquals(4, threads.size());
                assertEquals(9, db.stock());
                for (int i = 0; i < batch.size(); i++) {
                    if (i == 3) verify(client, never()).ack(batch.get(i));
                    else verify(client).ack(batch.get(i));
                    assertEquals(Integer.valueOf(i == 3 ? 1 : 4), db.orders.selectById(101L + i).getStatus());
                }
                // 修复失败夹具后只重投这一条，不回滚或重放已成功的七条事务。
                db.jdbc.update("UPDATE tb_voucher_order SET expire_at=TIMESTAMPADD(SECOND,-2,CURRENT_TIMESTAMP) WHERE id=104");
                when(client.receive(8, Duration.ofSeconds(30))).thenReturn(Collections.singletonList(batch.get(3)));
                worker.consume(client);
                verify(client).ack(batch.get(3));
                assertEquals(10, db.stock());
                assertEquals(8, db.jdbc.queryForObject("SELECT COUNT(*) FROM tb_order_outbox WHERE event_type='REDIS_STOCK_RELEASE'", Integer.class).intValue());
            } finally { release.countDown(); caller.shutdownNow(); }
        }
    }

    @Test void busyLoopDoesNotWaitOneSecondBetweenNonemptyBatches() throws Exception {
        OrderTimeoutConsumerProperties properties = new OrderTimeoutConsumerProperties();
        properties.setEnabled(true); properties.setPollMs(60000);
        CountDownLatch secondBatch = new CountDownLatch(1);
        // 使用正式后台循环，代替网络接收以隔离调度行为：若还存在固定等待，此用例会超时。
        RocketMqTimeoutConsumer worker = new RocketMqTimeoutConsumer(new OrderOutboxProperties(), properties,
                mock(OrderTimeoutHandler.class)) {
            private int calls;
            @Override public synchronized int consumeOnce() throws Exception {
                if (++calls == 1) return 8;
                secondBatch.countDown();
                Thread.sleep(60000);
                return 0;
            }
        };
        try (RocketMqTimeoutConsumer managed = worker) {
            worker.start();
            assertTrue(secondBatch.await(3, TimeUnit.SECONDS), "有消息不应按pollMs休眠");
        }
    }

    @Test void closeWaitsForInflightMessageAndThenRejectsFurtherReceive() throws Exception {
        CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        OrderTimeoutHandler handler = mock(OrderTimeoutHandler.class);
        when(handler.handle(anyString())).thenAnswer(call -> { entered.countDown(); release.await(); return true; });
        SimpleConsumer client = OrderTimeoutConsumerTest.client(OrderTimeoutConsumerTest.message(OrderTimeoutConsumerTest.payload(101)));
        RocketMqTimeoutConsumer worker = new RocketMqTimeoutConsumer(new OrderOutboxProperties(), new OrderTimeoutConsumerProperties(), handler);
        org.springframework.test.util.ReflectionTestUtils.setField(worker, "consumer", client);
        ExecutorService callers = Executors.newFixedThreadPool(2);
        try {
            Future<Integer> processing = callers.submit(() -> worker.consume(client));
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            Future<?> closing = callers.submit(() -> { worker.close(); return null; });
            assertThrows(TimeoutException.class, () -> closing.get(100, TimeUnit.MILLISECONDS));
            verify(client, never()).close();
            release.countDown();
            processing.get(5, TimeUnit.SECONDS); closing.get(5, TimeUnit.SECONDS);
            verify(client).ack(any());
            assertEquals(0, worker.consume(client));
            verify(client).receive(8, Duration.ofSeconds(30));
            org.mockito.InOrder order = inOrder(client);
            order.verify(client).ack(any());
            order.verify(client).close();
        } finally { release.countDown(); worker.close(); callers.shutdownNow(); }
    }

    @Test void shutdownTimeoutLeavesRunningAndQueuedMessagesUnacked() throws Exception {
        CountDownLatch entered = new CountDownLatch(4), block = new CountDownLatch(1);
        OrderTimeoutHandler handler = mock(OrderTimeoutHandler.class);
        when(handler.handle(anyString())).thenAnswer(call -> { entered.countDown(); block.await(); return true; });
        SimpleConsumer client = mock(SimpleConsumer.class);
        List<MessageView> batch = new ArrayList<>();
        for (int i = 0; i < 8; i++) batch.add(OrderTimeoutConsumerTest.message(OrderTimeoutConsumerTest.payload(101 + i)));
        when(client.receive(8, Duration.ofSeconds(30))).thenReturn(batch);
        OrderTimeoutConsumerProperties properties = new OrderTimeoutConsumerProperties();
        properties.setShutdownSeconds(1);
        RocketMqTimeoutConsumer worker = new RocketMqTimeoutConsumer(new OrderOutboxProperties(), properties, handler);
        ExecutorService caller = Executors.newSingleThreadExecutor();
        try {
            Future<Integer> processing = caller.submit(() -> worker.consume(client));
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            worker.close();
            processing.get(5, TimeUnit.SECONDS);
            verify(client, never()).ack(any());
            verify(handler, times(4)).handle(anyString());
        } finally { block.countDown(); worker.close(); caller.shutdownNow(); }
    }

    @Test void emptyAndFailedReceivesBackOffInsteadOfSpinning() throws Exception {
        for (boolean fail : new boolean[]{false, true}) {
            OrderTimeoutConsumerProperties properties = new OrderTimeoutConsumerProperties();
            properties.setEnabled(true); properties.setPollMs(60000);
            CountDownLatch first = new CountDownLatch(1);
            AtomicInteger calls = new AtomicInteger();
            try (RocketMqTimeoutConsumer worker = new RocketMqTimeoutConsumer(new OrderOutboxProperties(), properties,
                    mock(OrderTimeoutHandler.class)) {
                @Override public synchronized int consumeOnce() {
                    calls.incrementAndGet(); first.countDown();
                    if (fail) throw new IllegalStateException("模拟接收故障");
                    return 0;
                }
            }) {
                worker.start();
                assertTrue(first.await(5, TimeUnit.SECONDS));
                Thread.sleep(100);
                assertEquals(1, calls.get(), "空轮次/故障应退避，不继续空转");
            }
        }
    }

    @Test void unexpectedThreadErrorIsReportedAfterOtherMessagesFinish() throws Exception {
        MessageView broken = OrderTimeoutConsumerTest.message(OrderTimeoutConsumerTest.payload(101));
        MessageView good = OrderTimeoutConsumerTest.message(OrderTimeoutConsumerTest.payload(102));
        OrderTimeoutHandler handler = mock(OrderTimeoutHandler.class);
        // payload带当前时间，使用固定正文从消息读取，避免跨毫秒匹配失效。
        String brokenBody = java.nio.charset.StandardCharsets.UTF_8.decode(broken.getBody().asReadOnlyBuffer()).toString();
        when(handler.handle(brokenBody)).thenThrow(new AssertionError("模拟线程未预期错误"));
        String goodBody = java.nio.charset.StandardCharsets.UTF_8.decode(good.getBody().asReadOnlyBuffer()).toString();
        when(handler.handle(goodBody)).thenReturn(true);
        SimpleConsumer client = mock(SimpleConsumer.class);
        when(client.receive(8, Duration.ofSeconds(30))).thenReturn(Arrays.asList(broken, good));
        try (RocketMqTimeoutConsumer worker = new RocketMqTimeoutConsumer(new OrderOutboxProperties(),
                new OrderTimeoutConsumerProperties(), handler)) {
            assertThrows(IllegalStateException.class, () -> worker.consume(client));
            verify(client, never()).ack(broken);
            verify(client).ack(good);
        }
    }
}
