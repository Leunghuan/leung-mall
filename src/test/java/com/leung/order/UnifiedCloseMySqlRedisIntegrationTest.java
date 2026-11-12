package com.leung.order;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import com.leung.config.OrderOutboxProperties;
import com.leung.config.StockReleaseProperties;
import com.leung.dto.OrderCloseResult;
import com.leung.entity.OrderOutbox;
import com.leung.mapper.OrderOutboxMapper;
import com.leung.mapper.SeckillVoucherMapper;
import com.leung.mapper.VoucherOrderMapper;
import com.leung.service.OrderCloseService;
import com.leung.service.OrderOutboxService;
import com.leung.service.RedisStockReleaseExecutor;
import com.leung.task.RedisStockReleaseTask;
import com.leung.utils.RedisConstants;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.mybatis.spring.SqlSessionTemplate;
import org.redisson.Redisson;
import org.redisson.api.RedissonClient;
import org.redisson.config.Config;
import org.redisson.spring.data.connection.RedissonConnectionFactory;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.Arrays;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/** 真实MySQL/Redis验证两入口竞争、500条游标及归还恢复；不依赖旧Kafka取消消息。 */
@EnabledIfEnvironmentVariable(named = "STAGE6_MYSQL_URL", matches = ".+")
class UnifiedCloseMySqlRedisIntegrationTest {
    @Test void scanAndRocketEntryConvergeWithPersistentRedisRelease() throws Exception {
        String url = System.getenv("STAGE6_MYSQL_URL");
        assertTrue(url.matches("jdbc:mysql://192\\.168\\.30\\.100:3306/leung_stock_step6_test_[0-9a-f]{12}\\?.*"));
        DriverManagerDataSource source = new DriverManagerDataSource(url,
                System.getenv("STAGE6_MYSQL_USER"), System.getenv("STAGE6_MYSQL_PASSWORD")) {
            @Override public Connection getConnection() throws SQLException {
                Connection connection = super.getConnection();
                try (java.sql.Statement statement = connection.createStatement()) { statement.execute("SET time_zone='+08:00'"); }
                return connection;
            }
        };
        JdbcTemplate jdbc = new JdbcTemplate(source);
        MybatisConfiguration cfg = new MybatisConfiguration(); cfg.setMapUnderscoreToCamelCase(true);
        cfg.addMapper(VoucherOrderMapper.class); cfg.addMapper(SeckillVoucherMapper.class); cfg.addMapper(OrderOutboxMapper.class);
        MybatisSqlSessionFactoryBean factory = new MybatisSqlSessionFactoryBean();
        factory.setDataSource(source); factory.setConfiguration(cfg);
        SqlSessionTemplate template = new SqlSessionTemplate(factory.getObject());
        Config nativeConfig = new Config(); nativeConfig.setThreads(2).setNettyThreads(2);
        nativeConfig.useSingleServer().setAddress("redis://127.0.0.1:" + System.getenv("STAGE2_REDIS_PORT"))
                .setConnectionMinimumIdleSize(1).setConnectionPoolSize(2);
        RedissonClient redisson = Redisson.create(nativeConfig);
        StringRedisTemplate redis = new StringRedisTemplate(new RedissonConnectionFactory(redisson)); redis.afterPropertiesSet();
        long id = 700000000000000800L;

        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.register(StageTwoDatabase.TxConfig.class);
            context.registerBean(DataSourceTransactionManager.class, () -> new DataSourceTransactionManager(source));
            context.registerBean(VoucherOrderMapper.class, () -> template.getMapper(VoucherOrderMapper.class));
            context.registerBean(SeckillVoucherMapper.class, () -> template.getMapper(SeckillVoucherMapper.class));
            context.registerBean(OrderOutboxMapper.class, () -> template.getMapper(OrderOutboxMapper.class));
            context.registerBean(OrderOutboxProperties.class, OrderOutboxProperties::new);
            context.registerBean(OrderCloseService.class); context.registerBean(OrderOutboxService.class); context.refresh();
            jdbc.update("INSERT INTO tb_seckill_voucher(voucher_id,stock,begin_time,end_time,create_time,update_time)"
                    + " VALUES(808,0,NOW()-INTERVAL 1 HOUR,NOW()+INTERVAL 1 HOUR,NOW(),NOW())");
            java.util.List<Object[]> rows = new java.util.ArrayList<>();
            for (long orderId = id; orderId < id + 502; orderId++) rows.add(new Object[]{orderId, orderId});
            jdbc.batchUpdate("INSERT INTO tb_voucher_order(id,user_id,voucher_id,status,create_time,expire_at,update_time)"
                    + " VALUES(?,?,808,1,NOW()-INTERVAL 20 MINUTE,NOW()-INTERVAL 5 SECOND,NOW())", rows);
            jdbc.update("INSERT INTO tb_voucher_order(id,user_id,voucher_id,status,create_time,expire_at,update_time)"
                    + " VALUES(?,?,808,1,NOW(),NOW()+INTERVAL 1 HOUR,NOW())", id + 502, id + 502);
            jdbc.update("INSERT INTO tb_voucher_order(id,user_id,voucher_id,status,create_time,expire_at,update_time)"
                    + " VALUES(?,?,808,2,NOW(),NOW()-INTERVAL 5 SECOND,NOW())", id + 503, id + 503);
            redis.opsForValue().set(RedisConstants.seckillStockKey(808L), "0");
            for (long orderId = id; orderId < id + 504; orderId++) redis.opsForHash().put(
                    RedisConstants.seckillOrderKey(808L), String.valueOf(orderId), String.valueOf(orderId));
            OrderCloseService close = context.getBean(OrderCloseService.class);
            VoucherOrderMapper realOrders = context.getBean(VoucherOrderMapper.class);
            VoucherOrderMapper scanOrders = mock(VoucherOrderMapper.class, delegatesTo(realOrders));
            com.leung.task.OrderTimeoutTask scanner = new com.leung.task.OrderTimeoutTask(scanOrders, close, redisson,
                    new com.leung.config.OrderTimeoutScanProperties());
            java.util.concurrent.ExecutorService racers = java.util.concurrent.Executors.newFixedThreadPool(2);
            java.util.concurrent.CountDownLatch go = new java.util.concurrent.CountDownLatch(1);
            long racedId = id + 501;
            try {
                java.util.List<java.util.concurrent.Future<?>> done = new java.util.ArrayList<>();
                done.add(racers.submit(() -> { go.await(); scanner.scanTimeoutOrders(); return null; }));
                done.add(racers.submit(() -> { go.await(); new com.leung.service.OrderTimeoutHandler(close).handle(
                        OrderTimeoutConsumerTest.payload(racedId)); return null; }));
                go.countDown();
                for (java.util.concurrent.Future<?> future : done) future.get(90, java.util.concurrent.TimeUnit.SECONDS);
            } finally { racers.shutdownNow(); }
            verify(scanOrders, atLeast(2)).expiredPage(any(), any(), any(), eq(500));
            assertEquals(Integer.valueOf(502), jdbc.queryForObject("SELECT stock FROM tb_seckill_voucher WHERE voucher_id=808", Integer.class));
            assertEquals(Integer.valueOf(502), jdbc.queryForObject("SELECT COUNT(*) FROM tb_voucher_order WHERE id>=? AND id<? AND status=4", Integer.class, id, id+502));
            assertEquals(Integer.valueOf(1), realOrders.selectById(id+502).getStatus());
            assertEquals(Integer.valueOf(2), realOrders.selectById(id+503).getStatus());
            OrderOutboxService tasks = context.getBean(OrderOutboxService.class);
            OrderOutboxMapper events = context.getBean(OrderOutboxMapper.class);
            StockReleaseProperties props = new StockReleaseProperties(); props.setEnabled(true);
            RedisStockReleaseExecutor executor = new RedisStockReleaseExecutor(realOrders, context.getBean(SeckillVoucherMapper.class), redis);
            java.util.concurrent.atomic.AtomicBoolean dropConfirmation = new java.util.concurrent.atomic.AtomicBoolean(true);
            OrderOutboxService failing = mock(OrderOutboxService.class, delegatesTo(tasks));
            doAnswer(call -> {
                if (dropConfirmation.getAndSet(false)) throw new DataAccessResourceFailureException("模拟归还后数据库确认失败");
                return tasks.succeed(call.getArgument(0));
            }).when(failing).succeed(any());
            RedisStockReleaseTask releases = new RedisStockReleaseTask(failing, executor, props);
            int expectedEvents = 502;
            for (int round = 0; round < 40; round++) {
                releases.releaseOnce();
                Integer pending = jdbc.queryForObject("SELECT COUNT(*) FROM tb_order_outbox WHERE order_id>=? AND order_id<? AND status='PENDING'", Integer.class, id, id+502);
                if (pending == 0) break;
            }
            assertFalse(dropConfirmation.get());
            assertEquals("502", redis.opsForValue().get(RedisConstants.seckillStockKey(808L)));
            jdbc.update("UPDATE tb_order_outbox SET lease_until=NOW()-INTERVAL 1 SECOND WHERE order_id>=? AND order_id<? AND status='PROCESSING'", id, id+502);
            releases.releaseOnce();
            assertEquals(Integer.valueOf(expectedEvents), jdbc.queryForObject("SELECT COUNT(*) FROM tb_order_outbox WHERE order_id>=? AND order_id<? AND status='SUCCEEDED'", Integer.class, id, id+502));
            assertEquals("502", redis.opsForValue().get(RedisConstants.seckillStockKey(808L)));
            assertEquals(String.valueOf(racedId), redis.opsForHash().get(RedisConstants.seckillOrderKey(808L), String.valueOf(racedId)));
            assertEquals(Long.valueOf(-1), redis.getExpire(RedisConstants.stockReleaseMarkerKey(racedId)));
            System.out.println("[UNIFIED_CLOSE_REAL_PASS] mysqlStock=502 redisStock=502 releaseTasks=502 pagesAtLeast=2 twoEntriesIdempotent=true redisConfirmationRecovery=true");
        } finally {
            java.util.List<String> keys = new java.util.ArrayList<>();
            keys.add(RedisConstants.seckillStockKey(808L)); keys.add(RedisConstants.seckillOrderKey(808L));
            for (long orderId = id; orderId < id + 504; orderId++) keys.add(RedisConstants.stockReleaseMarkerKey(orderId));
            redis.delete(keys);
            redisson.shutdown();
        }
    }
}
