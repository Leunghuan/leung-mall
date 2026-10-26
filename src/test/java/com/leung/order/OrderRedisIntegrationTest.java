package com.leung.order;

import com.leung.config.OrderPipelineProperties;
import com.leung.dto.mq.OrderCreatedMessage;
import com.leung.mq.OrderStreamStore;
import com.leung.service.RedisReservationStore;
import com.leung.service.SeckillStockService;
import com.leung.utils.RedisConstants;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.redisson.Redisson;
import org.redisson.api.RedissonClient;
import org.redisson.config.Config;
import org.redisson.spring.data.connection.RedissonConnectionFactory;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * 显式启用的真实 Redis 测试：只使用随机业务编号和独立 Stream，绝不 FLUSHDB。
 * 推荐连接临时 Redis，STAGE2_REDIS_PORT 指定端口；无该变量时离线测试跳过此类。
 */
@EnabledIfEnvironmentVariable(named = "STAGE2_REDIS_PORT", matches = ".+")
class OrderRedisIntegrationTest {
    RedisConnectionFactory connection;
    RedissonClient redisson;
    StringRedisTemplate redis;
    OrderPipelineProperties properties;
    RedisReservationStore store;
    OrderStreamStore stream;
    SeckillStockService stock;
    Long voucher;
    Long user;
    Long first;
    Long second;

    @BeforeEach void connect() {
        RedisStandaloneConfiguration cfg = new RedisStandaloneConfiguration(
                System.getenv().getOrDefault("STAGE2_REDIS_HOST", "127.0.0.1"),
                Integer.parseInt(System.getenv("STAGE2_REDIS_PORT")));
        String password = System.getenv("STAGE2_REDIS_PASSWORD");
        if (password != null && !password.isEmpty()) cfg.setPassword(password);
        if (useRedisson()) {
            Config nativeConfig = new Config();
            nativeConfig.setThreads(2).setNettyThreads(2);
            nativeConfig.useSingleServer().setAddress("redis://" + cfg.getHostName() + ":" + cfg.getPort())
                    .setPassword(password == null || password.isEmpty() ? null : password)
                    .setConnectionMinimumIdleSize(1).setConnectionPoolSize(2);
            redisson = Redisson.create(nativeConfig);
            connection = new RedissonConnectionFactory(redisson);
        } else {
            LettuceConnectionFactory lettuce = new LettuceConnectionFactory(cfg);
            lettuce.afterPropertiesSet();
            connection = lettuce;
        }
        redis = new StringRedisTemplate(connection);
        redis.afterPropertiesSet();
        long seed = Math.abs(UUID.randomUUID().getMostSignificantBits() >>> 12);
        voucher = seed; user = seed + 1; first = seed + 2; second = seed + 3;
        properties = new OrderPipelineProperties();
        properties.setStreamKey("test:stage2:stream:" + seed);
        store = new RedisReservationStore(redis, properties);
        stream = new OrderStreamStore(redis, properties);
        stock = new SeckillStockService();
        ReflectionTestUtils.setField(stock, "stringRedisTemplate", redis);
        redis.opsForValue().set(RedisConstants.seckillStockKey(voucher), "2");
    }

    @AfterEach void clean() {
        if (redis != null) redis.delete(Arrays.asList(RedisConstants.seckillStockKey(voucher),
                RedisConstants.seckillOrderKey(voucher), RedisReservationStore.metaKey(first),
                RedisReservationStore.metaKey(second), properties.getStreamKey()));
        if (connection instanceof LettuceConnectionFactory) ((LettuceConnectionFactory) connection).destroy();
        if (redisson != null) redisson.shutdown();
    }

    boolean useRedisson() { return false; }

    @Test void reserveStoresEventAndOriginalTimestampAndRejectsDuplicate() {
        // 超过 JavaScript/Lua double 的精确整数范围，订单号仍须逐字节保留。
        first = 9007199254740993L;
        assertEquals(Long.valueOf(0), store.reserve(voucher, user, first, "test"));
        assertEquals("1", redis.opsForValue().get(RedisConstants.seckillStockKey(voucher)));
        OrderCreatedMessage accepted = store.find(first);
        assertEquals(first, accepted.getOrderId());
        assertTrue(Math.abs(System.currentTimeMillis() - accepted.getReservedAt()) < 10000);
        assertEquals(Long.valueOf(2), store.reserve(voucher, user, second, "test"));
        assertEquals(Long.valueOf(1), redis.opsForStream().size(properties.getStreamKey()));
    }

    @Test void wrongStreamTypeIsDetectedBeforeAnyStockMutation() {
        redis.opsForValue().set(properties.getStreamKey(), "wrong-type");
        assertThrows(Exception.class, () -> store.reserve(voucher, user, first, "test"));
        assertEquals("2", redis.opsForValue().get(RedisConstants.seckillStockKey(voucher)));
        assertFalse(redis.hasKey(RedisConstants.seckillOrderKey(voucher)));
        assertNull(store.find(first));
    }

    @Test void xaddFailureExplicitlyCompensatesStockAndLedger() {
        // 用 Redis 允许的最大 Stream ID 使下一次 XADD * 必定失败，验证首次写入后的补偿分支。
        // Redisson 不支持通用 connection.execute，夹具也使用两种驱动都支持的脚本 API。
        org.springframework.data.redis.core.script.DefaultRedisScript<String> setup =
                new org.springframework.data.redis.core.script.DefaultRedisScript<>(
                        "return redis.call('XADD', KEYS[1], ARGV[1], 'test', 'value')", String.class);
        redis.execute(setup, Collections.singletonList(properties.getStreamKey()),
                "18446744073709551615-18446744073709551615");
        assertThrows(Exception.class, () -> store.reserve(voucher, user, first, "test"));
        assertEquals("2", redis.opsForValue().get(RedisConstants.seckillStockKey(voucher)));
        assertNull(redis.opsForHash().get(RedisConstants.seckillOrderKey(voucher), user.toString()));
        assertNull(store.find(first));
    }

    @Test void groupStartsAtZeroAndAnotherConsumerCanClaimUnacknowledgedEvent() {
        store.reserve(voucher, user, first, "test");
        stream.ensureGroup();
        stream.ensureGroup();
        List<MapRecord<String, String, String>> read = stream.read("old-process", 10);
        assertEquals(1, read.size());
        assertEquals(1, stream.pendingCount());
        MapRecord<String, String, String> claimed = stream.claim("new-process", read.get(0).getId(), 0).get(0);
        assertEquals(first.toString(), claimed.getValue().get("orderId"));
        assertEquals("new-process", stream.pending("0-0", 10).get(0).getConsumerName());
        stream.acknowledge(claimed.getId());
        assertEquals(0, stream.pendingCount());
        assertEquals(Long.valueOf(0), redis.opsForStream().size(properties.getStreamKey()));
    }

    @Test void releaseIsIdempotentAndOldOrderCannotDeleteNewReservation() {
        store.reserve(voucher, user, first, "test");
        assertEquals(1, stock.reconcileRollback(voucher, user, first));
        assertEquals(0, stock.reconcileRollback(voucher, user, first));
        assertEquals("2", redis.opsForValue().get(RedisConstants.seckillStockKey(voucher)));
        store.reserve(voucher, user, second, "test");
        assertEquals(0, stock.reconcileRollback(voucher, user, first));
        assertEquals(second.toString(), redis.opsForHash().get(RedisConstants.seckillOrderKey(voucher), user.toString()));
        assertEquals("1", redis.opsForValue().get(RedisConstants.seckillStockKey(voucher)));
    }

    @Test void expiredStockIsNotRecreatedByRelease() {
        store.reserve(voucher, user, first, "test");
        redis.delete(RedisConstants.seckillStockKey(voucher));
        assertEquals(2, stock.reconcileRollback(voucher, user, first));
        assertFalse(redis.hasKey(RedisConstants.seckillStockKey(voucher)));
        assertEquals(0, stock.reconcileRollback(voucher, user, first));
    }

    @Test void dedicatedStreamRefusesAdditionalConsumerGroup() {
        stream.ensureGroup();
        redis.opsForStream().createGroup(properties.getStreamKey(),
                org.springframework.data.redis.connection.stream.ReadOffset.from("0-0"), "unrelated-group");
        assertThrows(IllegalStateException.class, stream::ensureGroup);
    }
}
