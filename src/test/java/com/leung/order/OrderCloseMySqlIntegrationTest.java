package com.leung.order;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import com.leung.dto.OrderCloseResult;
import com.leung.mapper.OrderOutboxMapper;
import com.leung.mapper.SeckillVoucherMapper;
import com.leung.mapper.VoucherOrderMapper;
import com.leung.service.OrderCloseService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.*;
import static org.junit.jupiter.api.Assertions.*;

/** 真实MySQL隔离库验证行锁、条件关单及事件失败回滚；不接MQ或Redis。 */
@EnabledIfEnvironmentVariable(named = "STAGE3_CLOSE_MYSQL_URL", matches = ".+")
class OrderCloseMySqlIntegrationTest {
    @Test void mysqlConcurrentCloseAndOutboxFailureAreAtomic() throws Exception {
        String url = System.getenv("STAGE3_CLOSE_MYSQL_URL");
        assertTrue(url.matches("jdbc:mysql://192\\.168\\.30\\.100:3306/leung_close_step5_test_[0-9a-f]{12}\\?.*"));
        DriverManagerDataSource source = new DriverManagerDataSource(url,
                System.getenv("STAGE3_CLOSE_MYSQL_USER"), System.getenv("STAGE3_CLOSE_MYSQL_PASSWORD")) {
            @Override public Connection getConnection() throws SQLException {
                Connection connection = super.getConnection();
                try (java.sql.Statement statement = connection.createStatement()) { statement.execute("SET time_zone='+08:00'"); }
                return connection;
            }
        };
        JdbcTemplate jdbc = new JdbcTemplate(source);
        MybatisConfiguration cfg = new MybatisConfiguration();
        cfg.setMapUnderscoreToCamelCase(true);
        cfg.addMapper(VoucherOrderMapper.class);
        cfg.addMapper(SeckillVoucherMapper.class);
        cfg.addMapper(OrderOutboxMapper.class);
        MybatisSqlSessionFactoryBean factory = new MybatisSqlSessionFactoryBean();
        factory.setDataSource(source); factory.setConfiguration(cfg);
        SqlSessionTemplate template = new SqlSessionTemplate(factory.getObject());
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.register(StageTwoDatabase.TxConfig.class);
            context.registerBean(DataSourceTransactionManager.class, () -> new DataSourceTransactionManager(source));
            context.registerBean(VoucherOrderMapper.class, () -> template.getMapper(VoucherOrderMapper.class));
            context.registerBean(SeckillVoucherMapper.class, () -> template.getMapper(SeckillVoucherMapper.class));
            context.registerBean(OrderOutboxMapper.class, () -> template.getMapper(OrderOutboxMapper.class));
            context.registerBean(OrderCloseService.class);
            context.refresh();
            OrderCloseService service = context.getBean(OrderCloseService.class);
            jdbc.update("INSERT INTO tb_seckill_voucher(voucher_id,stock,begin_time,end_time,create_time,update_time)"
                    + " VALUES(1,9,NOW()-INTERVAL 1 HOUR,NOW()+INTERVAL 1 HOUR,NOW(),NOW())");
            insert(jdbc, 101, -5);
            ExecutorService pool = Executors.newFixedThreadPool(4);
            int closed = 0;
            try {
                List<Callable<OrderCloseResult>> jobs = new ArrayList<>();
                for (int i = 0; i < 12; i++) jobs.add(() -> service.closeExpiredOrder(101L));
                for (Future<OrderCloseResult> result : pool.invokeAll(jobs)) {
                    OrderCloseResult value = result.get(10, TimeUnit.SECONDS);
                    if (value == OrderCloseResult.CLOSED) closed++;
                    else assertEquals(OrderCloseResult.ALREADY_CLOSED, value);
                }
            } finally { pool.shutdownNow(); }
            assertEquals(1, closed);
            assertEquals(Integer.valueOf(10), jdbc.queryForObject("SELECT stock FROM tb_seckill_voucher WHERE voucher_id=1", Integer.class));
            assertEquals(1, releaseCount(jdbc, 101));
            assertEquals(OrderCloseResult.ALREADY_CLOSED, service.closeExpiredOrder(101L));

            insert(jdbc, 102, 60);
            assertEquals(OrderCloseResult.NOT_EXPIRED, service.closeExpiredOrder(102L));
            insert(jdbc, 103, -5);
            jdbc.update("UPDATE tb_voucher_order SET status=2 WHERE id=103");
            assertEquals(OrderCloseResult.NOT_UNPAID, service.closeExpiredOrder(103L));
            assertEquals(0, releaseCount(jdbc, 102)); assertEquals(0, releaseCount(jdbc, 103));

            insert(jdbc, 104, -5);
            jdbc.update("INSERT INTO tb_order_outbox(event_id,event_type,order_id,payload)"
                    + " VALUES('REDIS_STOCK_RELEASE:104','REDIS_STOCK_RELEASE',999,'{}')");
            assertThrows(DuplicateKeyException.class, () -> service.closeExpiredOrder(104L));
            assertEquals(Integer.valueOf(1), jdbc.queryForObject("SELECT status FROM tb_voucher_order WHERE id=104", Integer.class));
            assertEquals(Integer.valueOf(10), jdbc.queryForObject("SELECT stock FROM tb_seckill_voucher WHERE voucher_id=1", Integer.class));
            assertEquals(Integer.valueOf(1), jdbc.queryForObject("SELECT cancel_time IS NULL FROM tb_voucher_order WHERE id=104", Integer.class));
            assertEquals(0, releaseCount(jdbc, 104));
            jdbc.update("DELETE FROM tb_order_outbox WHERE event_id='REDIS_STOCK_RELEASE:104'");
            assertEquals(OrderCloseResult.CLOSED, service.closeExpiredOrder(104L));
            assertEquals(Integer.valueOf(11), jdbc.queryForObject("SELECT stock FROM tb_seckill_voucher WHERE voucher_id=1", Integer.class));
            assertEquals(1, releaseCount(jdbc, 104));

            insert(jdbc, 105, -5);
            jdbc.update("DELETE FROM tb_seckill_voucher WHERE voucher_id=1");
            assertThrows(IllegalStateException.class, () -> service.closeExpiredOrder(105L));
            assertEquals(Integer.valueOf(1), jdbc.queryForObject("SELECT status FROM tb_voucher_order WHERE id=105", Integer.class));
            assertEquals(0, releaseCount(jdbc, 105));
            System.out.println("[ORDER_CLOSE_MYSQL_PASS] MySQL并发关单仅一次，未到期/已支付不关闭，事件失败及缺库存时整笔回滚");
        }
    }

    private void insert(JdbcTemplate jdbc, long id, int expireSeconds) {
        jdbc.update("INSERT INTO tb_voucher_order(id,user_id,voucher_id,status,create_time,expire_at,update_time)"
                + " VALUES(?,?,1,1,NOW(),TIMESTAMPADD(SECOND,?,NOW()),NOW())", id, id, expireSeconds);
    }
    private int releaseCount(JdbcTemplate jdbc, long orderId) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM tb_order_outbox WHERE order_id=? AND event_type='REDIS_STOCK_RELEASE'", Integer.class, orderId);
    }
}
