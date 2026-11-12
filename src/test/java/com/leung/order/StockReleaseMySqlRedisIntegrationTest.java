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

/** 真实MySQL隔离库+独立Redis+实际Redisson，串起关单待办到幂等归还，不接消息消费者。 */
@EnabledIfEnvironmentVariable(named = "STAGE6_MYSQL_URL", matches = ".+")
class StockReleaseMySqlRedisIntegrationTest {
    @Test void committedCloseAndRedisSuccessGapConvergeWithoutDoubleCredit() throws Exception {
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
        long id = 700000000000000001L;
        String marker = RedisConstants.stockReleaseMarkerKey(id);
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.register(StageTwoDatabase.TxConfig.class);
            context.registerBean(DataSourceTransactionManager.class, () -> new DataSourceTransactionManager(source));
            context.registerBean(VoucherOrderMapper.class, () -> template.getMapper(VoucherOrderMapper.class));
            context.registerBean(SeckillVoucherMapper.class, () -> template.getMapper(SeckillVoucherMapper.class));
            context.registerBean(OrderOutboxMapper.class, () -> template.getMapper(OrderOutboxMapper.class));
            context.registerBean(OrderOutboxProperties.class, OrderOutboxProperties::new);
            context.registerBean(OrderCloseService.class); context.registerBean(OrderOutboxService.class); context.refresh();
            jdbc.update("INSERT INTO tb_seckill_voucher(voucher_id,stock,begin_time,end_time,create_time,update_time)"
                    + " VALUES(1,9,NOW()-INTERVAL 1 HOUR,NOW()+INTERVAL 1 HOUR,NOW(),NOW())");
            jdbc.update("INSERT INTO tb_voucher_order(id,user_id,voucher_id,status,create_time,expire_at,update_time)"
                    + " VALUES(?,?,1,1,NOW()-INTERVAL 20 MINUTE,NOW()-INTERVAL 5 SECOND,NOW())", id, id);
            assertEquals(OrderCloseResult.CLOSED, context.getBean(OrderCloseService.class).closeExpiredOrder(id));
            redis.opsForValue().set(RedisConstants.seckillStockKey(1L), "9");
            redis.opsForHash().put(RedisConstants.seckillOrderKey(1L), String.valueOf(id), String.valueOf(id));
            OrderOutboxService tasks = context.getBean(OrderOutboxService.class);
            OrderOutboxMapper events = context.getBean(OrderOutboxMapper.class);
            OrderOutbox event = events.selectOne(null);
            StockReleaseProperties props = new StockReleaseProperties(); props.setEnabled(true);
            RedisStockReleaseExecutor executor = new RedisStockReleaseExecutor(context.getBean(VoucherOrderMapper.class),
                    context.getBean(SeckillVoucherMapper.class), redis);
            OrderOutboxService failing = mock(OrderOutboxService.class, delegatesTo(tasks));
            doThrow(new DataAccessResourceFailureException("模拟Redis已成功但MySQL确认失败")).when(failing).succeed(any());
            new RedisStockReleaseTask(failing, executor, props).releaseOnce();
            assertEquals(OrderOutbox.PROCESSING, events.selectById(event.getId()).getStatus());
            assertEquals("10", redis.opsForValue().get(RedisConstants.seckillStockKey(1L)));
            jdbc.update("UPDATE tb_order_outbox SET lease_until=NOW()-INTERVAL 1 SECOND WHERE id=?", event.getId());
            new RedisStockReleaseTask(tasks, new RedisStockReleaseExecutor(context.getBean(VoucherOrderMapper.class),
                    context.getBean(SeckillVoucherMapper.class), redis), props).releaseOnce();
            assertEquals(OrderOutbox.SUCCEEDED, events.selectById(event.getId()).getStatus());
            assertEquals(Integer.valueOf(2), events.selectById(event.getId()).getAttempts());
            assertEquals(Integer.valueOf(10), jdbc.queryForObject("SELECT stock FROM tb_seckill_voucher WHERE voucher_id=1", Integer.class));
            assertEquals("10", redis.opsForValue().get(RedisConstants.seckillStockKey(1L)));
            assertEquals(String.valueOf(id), redis.opsForHash().get(RedisConstants.seckillOrderKey(1L), String.valueOf(id)));
            assertEquals(Long.valueOf(-1), redis.getExpire(marker));
            System.out.println("[STOCK_RELEASE_MYSQL_REDIS_PASS] cancel=4 mysqlStock=10 redisStock=10 attempts=2 ledgerPreserved=true");
        } finally {
            redis.delete(Arrays.asList(RedisConstants.seckillStockKey(1L), RedisConstants.seckillOrderKey(1L), marker));
            redisson.shutdown();
        }
    }
}
