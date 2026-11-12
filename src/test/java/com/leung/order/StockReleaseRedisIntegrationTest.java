package com.leung.order;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.leung.config.StockReleaseProperties;
import com.leung.dto.OrderCloseResult;
import com.leung.dto.mq.OrderCreatedMessage;
import com.leung.entity.OrderOutbox;
import com.leung.service.OrderOutboxService;
import com.leung.service.RedisStockReleaseExecutor;
import com.leung.task.RedisStockReleaseTask;
import com.leung.utils.RedisConstants;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.redisson.Redisson;
import org.redisson.api.RedissonClient;
import org.redisson.config.Config;
import org.redisson.spring.data.connection.RedissonConnectionFactory;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.*;
import java.util.concurrent.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/** 只连接独立临时Redis，真实Lua+H2事务；不写业务库，不启动消费者，不FLUSHDB。 */
@EnabledIfEnvironmentVariable(named = "STAGE2_REDIS_PORT", matches = ".+")
class StockReleaseRedisIntegrationTest {
    private StageTwoDatabase db;
    private RedisConnectionFactory connection;
    private RedissonClient redisson;
    private StringRedisTemplate redis;
    private RedisStockReleaseExecutor executor;
    private StockReleaseProperties properties;
    private long orderId;
    private String stockKey, ledgerKey, markerKey;
    private OrderOutbox event;

    boolean useRedisson() { return false; }

    @BeforeEach void prepare() throws Exception {
        db = new StageTwoDatabase();
        RedisStandaloneConfiguration cfg = new RedisStandaloneConfiguration(
                System.getenv().getOrDefault("STAGE2_REDIS_HOST", "127.0.0.1"),
                Integer.parseInt(System.getenv("STAGE2_REDIS_PORT")));
        if (useRedisson()) {
            Config nativeConfig = new Config();
            nativeConfig.setThreads(2).setNettyThreads(2);
            nativeConfig.useSingleServer().setAddress("redis://" + cfg.getHostName() + ":" + cfg.getPort())
                    .setConnectionMinimumIdleSize(1).setConnectionPoolSize(2);
            redisson = Redisson.create(nativeConfig);
            connection = new RedissonConnectionFactory(redisson);
        } else {
            LettuceConnectionFactory lettuce = new LettuceConnectionFactory(cfg);
            lettuce.afterPropertiesSet(); connection = lettuce;
        }
        redis = new StringRedisTemplate(connection); redis.afterPropertiesSet();
        orderId = 700000000000000000L + (UUID.randomUUID().getLeastSignificantBits() & 0xffffff);
        db.service.create(OrderCreatedMessage.builder().orderId(orderId).userId(orderId).voucherId(1L)
                .reservedAt(db.clock.millis()).createTime(db.clock.millis()).build());
        db.jdbc.update("UPDATE tb_voucher_order SET expire_at=TIMESTAMPADD(SECOND,-5,CURRENT_TIMESTAMP) WHERE id=?", orderId);
        db.jdbc.update("UPDATE tb_seckill_voucher SET end_time=? WHERE voucher_id=1",
                LocalDateTime.now(ZoneId.of("Asia/Shanghai")).plusHours(1));
        assertEquals(OrderCloseResult.CLOSED, db.closeService.closeExpiredOrder(orderId));
        event = db.outbox.selectOne(Wrappers.<OrderOutbox>lambdaQuery().eq(OrderOutbox::getOrderId, orderId)
                .eq(OrderOutbox::getEventType, OrderOutbox.REDIS_STOCK_RELEASE));
        stockKey = RedisConstants.seckillStockKey(1L);
        ledgerKey = RedisConstants.seckillOrderKey(1L);
        markerKey = RedisConstants.stockReleaseMarkerKey(orderId);
        redis.delete(Arrays.asList(stockKey, ledgerKey, markerKey));
        redis.opsForValue().set(stockKey, "9", Duration.ofMinutes(5));
        redis.opsForHash().put(ledgerKey, String.valueOf(orderId), String.valueOf(orderId));
        properties = new StockReleaseProperties(); properties.setEnabled(true);
        executor = new RedisStockReleaseExecutor(db.orders, db.realStocks, redis);
    }

    @AfterEach void cleanup() throws Exception {
        if (redis != null && markerKey != null) redis.delete(Arrays.asList(stockKey, ledgerKey, markerKey));
        if (connection instanceof LettuceConnectionFactory) ((LettuceConnectionFactory) connection).destroy();
        if (redisson != null) redisson.shutdown();
        if (db != null) db.close();
    }

    @Test void committedCloseIsRecoveredAndDuplicatesPreserveLedgerAndPermanentMarker() {
        task(db.outboxService, executor).releaseOnce();
        assertEquals(OrderOutbox.SUCCEEDED, db.outbox.selectById(event.getId()).getStatus());
        assertEquals("10", redis.opsForValue().get(stockKey));
        assertEquals(10, db.stock());
        assertEquals(String.valueOf(orderId), redis.opsForHash().get(ledgerKey, String.valueOf(orderId)));
        assertEquals(Long.valueOf(-1), redis.getExpire(markerKey));
        assertTrue(redis.getExpire(stockKey) > 0, "INCR不应移除原库存TTL");
        assertEquals(0, executor.release(event));
        assertEquals("10", redis.opsForValue().get(stockKey));
        System.out.println("[STOCK_RELEASE_REAL_PASS] driver=" + (useRedisson() ? "Redisson" : "Lettuce")
                + " stock=10 ledgerPreserved=true markerTTL=-1 duplicateNoIncrement=true");
    }

    @Test void redisSuccessThenDatabaseFailureRecoversWithoutSecondIncrement() {
        OrderOutboxService failing = mock(OrderOutboxService.class, delegatesTo(db.outboxService));
        doThrow(new DataAccessResourceFailureException("模拟Lua成功后数据库确认失败")).when(failing).succeed(any());
        RedisStockReleaseExecutor checked = spy(executor);
        doAnswer(call -> {
            assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
            return call.callRealMethod();
        }).when(checked).release(any());
        task(failing, checked).releaseOnce();
        assertEquals(OrderOutbox.PROCESSING, db.outbox.selectById(event.getId()).getStatus());
        assertEquals("10", redis.opsForValue().get(stockKey));
        db.jdbc.update("UPDATE tb_order_outbox SET lease_until=TIMESTAMPADD(SECOND,-1,CURRENT_TIMESTAMP) WHERE id=?", event.getId());
        RedisStockReleaseExecutor restarted = new RedisStockReleaseExecutor(db.orders, db.realStocks, redis);
        task(db.outboxService, restarted).releaseOnce();
        assertEquals(OrderOutbox.SUCCEEDED, db.outbox.selectById(event.getId()).getStatus());
        assertEquals(Integer.valueOf(2), db.outbox.selectById(event.getId()).getAttempts());
        assertEquals("10", redis.opsForValue().get(stockKey));
    }

    @Test void concurrentLuaCallsIncrementOnlyOnce() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(4);
        int returned = 0;
        try {
            List<Callable<Long>> jobs = new ArrayList<>();
            for (int i = 0; i < 12; i++) jobs.add(() -> executor.release(event));
            for (Future<Long> result : pool.invokeAll(jobs)) {
                long value = result.get(10, TimeUnit.SECONDS);
                if (value == 1) returned++; else assertEquals(0, value);
            }
        } finally { pool.shutdownNow(); }
        assertEquals(1, returned);
        assertEquals("10", redis.opsForValue().get(stockKey));
    }

    @Test void activeMissingStockKeepsRetryAndDoesNotRecreateUntilRepaired() {
        redis.delete(stockKey);
        task(db.outboxService, executor).releaseOnce();
        assertEquals(OrderOutbox.PENDING, db.outbox.selectById(event.getId()).getStatus());
        assertFalse(Boolean.TRUE.equals(redis.hasKey(stockKey)));
        assertFalse(Boolean.TRUE.equals(redis.hasKey(markerKey)));
        redis.opsForValue().set(stockKey, "9"); // 测试夹具修复原始预占后的余量，不是生产重建接口。
        db.jdbc.update("UPDATE tb_order_outbox SET next_retry_at=TIMESTAMPADD(SECOND,-1,CURRENT_TIMESTAMP) WHERE id=?", event.getId());
        task(db.outboxService, executor).releaseOnce();
        assertEquals(OrderOutbox.SUCCEEDED, db.outbox.selectById(event.getId()).getStatus());
        assertEquals("10", redis.opsForValue().get(stockKey));
    }

    @Test void endedActivitySkipsWithoutCreatingOrReopeningStock() {
        db.jdbc.update("UPDATE tb_seckill_voucher SET end_time=? WHERE voucher_id=1",
                LocalDateTime.now(ZoneId.of("Asia/Shanghai")).minusSeconds(5));
        redis.delete(stockKey);
        task(db.outboxService, executor).releaseOnce();
        assertEquals(OrderOutbox.SUCCEEDED, db.outbox.selectById(event.getId()).getStatus());
        assertFalse(Boolean.TRUE.equals(redis.hasKey(stockKey)));
        assertTrue(redis.opsForValue().get(markerKey).endsWith(":ENDED"));
        assertEquals(String.valueOf(orderId), redis.opsForHash().get(ledgerKey, String.valueOf(orderId)));
        assertEquals(0, executor.release(event));
    }

    @Test void wrongLedgerTypesAndMarkerFingerprintNeverChangeStock() {
        redis.opsForHash().put(ledgerKey, String.valueOf(orderId), "another-order");
        assertThrows(Exception.class, () -> executor.release(event));
        assertEquals("another-order", redis.opsForHash().get(ledgerKey, String.valueOf(orderId)));
        assertEquals("9", redis.opsForValue().get(stockKey));
        assertFalse(Boolean.TRUE.equals(redis.hasKey(markerKey)));
        redis.opsForHash().put(ledgerKey, String.valueOf(orderId), String.valueOf(orderId));
        redis.opsForValue().set(stockKey, "not-an-integer");
        assertThrows(Exception.class, () -> executor.release(event));
        assertFalse(Boolean.TRUE.equals(redis.hasKey(markerKey)));
        redis.opsForValue().set(stockKey, "9");
        redis.opsForHash().put(markerKey, "bad", "type");
        assertThrows(Exception.class, () -> executor.release(event));
        assertEquals("9", redis.opsForValue().get(stockKey));
        redis.delete(markerKey);
        redis.opsForValue().set(markerKey, "other-owner:RETURNED");
        assertThrows(Exception.class, () -> executor.release(event));
        assertEquals("9", redis.opsForValue().get(stockKey));
    }

    @Test void independentSwitchAndDatabaseRecheckPreventWrongRelease() {
        properties.setEnabled(false);
        task(db.outboxService, executor).releaseOnce();
        assertEquals(Integer.valueOf(0), db.outbox.selectById(event.getId()).getAttempts());
        properties.setEnabled(true);
        db.outboxProperties.setEnabled(true);
        // MQ投递器只会领取原到期事件，Redis待办不能被它拿走。
        OrderOutbox timeout = db.outbox.selectOne(Wrappers.<OrderOutbox>lambdaQuery()
                .eq(OrderOutbox::getOrderId, orderId).eq(OrderOutbox::getEventType, OrderOutbox.ORDER_TIMEOUT_CHECK));
        assertNull(db.outboxService.claim(timeout.getId(), OrderOutbox.REDIS_STOCK_RELEASE));
        assertNull(db.outboxService.claim(event.getId()));
        db.jdbc.update("UPDATE tb_voucher_order SET status=2 WHERE id=?", orderId);
        task(db.outboxService, executor).releaseOnce();
        assertEquals(OrderOutbox.FAILED, db.outbox.selectById(event.getId()).getStatus());
        assertEquals("9", redis.opsForValue().get(stockKey));
        assertFalse(Boolean.TRUE.equals(redis.hasKey(markerKey)));
    }

    private RedisStockReleaseTask task(OrderOutboxService tasks, RedisStockReleaseExecutor executor) {
        return new RedisStockReleaseTask(tasks, executor, properties);
    }
}
