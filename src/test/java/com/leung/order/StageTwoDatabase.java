package com.leung.order;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import com.leung.config.OrderPipelineProperties;
import com.leung.mapper.*;
import com.leung.service.OrderReservationService;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.FileSystemResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import org.springframework.transaction.annotation.EnableTransactionManagement;

import java.sql.Connection;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.Mockito.mock;

/** 业务经过真实 MyBatis-Plus 与 Spring 事务代理；JDBC 只用于准备数据和断言。 */
final class StageTwoDatabase implements AutoCloseable {
    final DriverManagerDataSource source = new DriverManagerDataSource(
            "jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=5000", "sa", "");
    final JdbcTemplate jdbc = new JdbcTemplate(source);
    final MutableClock clock = new MutableClock(System.currentTimeMillis());
    final OrderPipelineProperties properties = new OrderPipelineProperties();
    final OrderReservationMapper reservations;
    final VoucherOrderMapper orders;
    final SeckillVoucherMapper realStocks;
    final SeckillVoucherMapper stocks;
    final OrderReservationService service;
    final AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext();

    StageTwoDatabase() throws Exception {
        jdbc.execute("CREATE TABLE tb_voucher_order (id BIGINT PRIMARY KEY,user_id BIGINT,voucher_id BIGINT,"
                + "pay_type INT,status INT DEFAULT 1,create_time TIMESTAMP,pay_time TIMESTAMP,use_time TIMESTAMP,"
                + "refund_time TIMESTAMP,cancel_time TIMESTAMP,update_time TIMESTAMP,UNIQUE(user_id,voucher_id))");
        jdbc.execute("CREATE TABLE tb_seckill_voucher (voucher_id BIGINT PRIMARY KEY,stock INT,"
                + "create_time TIMESTAMP,begin_time TIMESTAMP,end_time TIMESTAMP,update_time TIMESTAMP)");
        jdbc.execute("CREATE TABLE tb_mq_consume_log (id BIGINT AUTO_INCREMENT PRIMARY KEY,"
                + "msg_id VARCHAR(64) UNIQUE,topic VARCHAR(64),consume_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP)");
        jdbc.update("INSERT INTO tb_seckill_voucher(voucher_id,stock) VALUES (1,10)");
        try (Connection connection = source.getConnection()) {
            ScriptUtils.executeSqlScript(connection, new FileSystemResource("initdb/07-order-reservation.sql"));
            // 迁移可重复执行；已有记录不能因此丢失。
            ScriptUtils.executeSqlScript(connection, new FileSystemResource("initdb/07-order-reservation.sql"));
        }
        MybatisConfiguration cfg = new MybatisConfiguration();
        cfg.setMapUnderscoreToCamelCase(true);
        cfg.addMapper(OrderReservationMapper.class);
        cfg.addMapper(VoucherOrderMapper.class);
        cfg.addMapper(SeckillVoucherMapper.class);
        cfg.addMapper(MqConsumeLogMapper.class);
        MybatisSqlSessionFactoryBean factory = new MybatisSqlSessionFactoryBean();
        factory.setDataSource(source);
        factory.setConfiguration(cfg);
        SqlSessionTemplate template = new SqlSessionTemplate(factory.getObject());
        reservations = template.getMapper(OrderReservationMapper.class);
        orders = template.getMapper(VoucherOrderMapper.class);
        realStocks = template.getMapper(SeckillVoucherMapper.class);
        // 委托真实 Mapper，只在并发测试中插入一个可控暂停点，不替代数据库行为。
        stocks = mock(SeckillVoucherMapper.class, delegatesTo(realStocks));
        context.register(TxConfig.class);
        context.registerBean(DataSourceTransactionManager.class, () -> new DataSourceTransactionManager(source));
        context.registerBean(OrderReservationMapper.class, () -> reservations);
        context.registerBean(VoucherOrderMapper.class, () -> orders);
        context.registerBean(SeckillVoucherMapper.class, () -> stocks);
        context.registerBean(MqConsumeLogMapper.class, () -> template.getMapper(MqConsumeLogMapper.class));
        context.registerBean(OrderPipelineProperties.class, () -> properties);
        context.registerBean(Clock.class, () -> clock);
        context.registerBean(OrderReservationService.class);
        context.refresh();
        service = context.getBean(OrderReservationService.class);
    }

    int stock() { return jdbc.queryForObject("SELECT stock FROM tb_seckill_voucher WHERE voucher_id=1", Integer.class); }
    int countOrders() { return jdbc.queryForObject("SELECT COUNT(*) FROM tb_voucher_order", Integer.class); }

    @Override public void close() throws Exception {
        context.close();
        try (Connection connection = source.getConnection(); java.sql.Statement statement = connection.createStatement()) {
            statement.execute("SHUTDOWN");
        }
    }

    @Configuration
    @EnableTransactionManagement(proxyTargetClass = true)
    static class TxConfig { }

    static final class MutableClock extends Clock {
        final AtomicLong time;
        MutableClock(long now) { time = new AtomicLong(now); }
        void advance(long ms) { time.addAndGet(ms); }
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return Clock.fixed(instant(), zone); }
        @Override public Instant instant() { return Instant.ofEpochMilli(time.get()); }
        @Override public long millis() { return time.get(); }
    }
}
