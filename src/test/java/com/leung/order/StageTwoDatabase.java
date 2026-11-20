package com.leung.order;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import com.leung.config.OrderPipelineProperties;
import com.leung.config.OrderOutboxProperties;
import com.leung.mapper.*;
import com.leung.service.OrderReservationService;
import com.leung.service.OrderOutboxService;
import com.leung.service.OrderCloseService;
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
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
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
    final OrderOutboxProperties outboxProperties = new OrderOutboxProperties();
    final VoucherMapper vouchers;
    final OrderReservationMapper reservations;
    final VoucherOrderMapper orders;
    final OrderOutboxMapper outbox;
    final SeckillVoucherMapper realStocks;
    final SeckillVoucherMapper stocks;
    final OrderReservationService service;
    final OrderOutboxService outboxService;
    final OrderCloseService closeService;
    final AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext();

    StageTwoDatabase() throws Exception {
        jdbc.execute("CREATE TABLE tb_voucher_order (id BIGINT PRIMARY KEY,user_id BIGINT,voucher_id BIGINT,"
                + "pay_type INT,status INT DEFAULT 1,create_time TIMESTAMP,expire_at TIMESTAMP,pay_time TIMESTAMP,use_time TIMESTAMP,"
                + "refund_time TIMESTAMP,cancel_time TIMESTAMP,update_time TIMESTAMP,UNIQUE(user_id,voucher_id))");
        jdbc.execute("ALTER TABLE tb_voucher_order ADD snapshot_version INT");
        jdbc.execute("ALTER TABLE tb_voucher_order ADD pay_amount BIGINT");
        jdbc.execute("ALTER TABLE tb_voucher_order ADD voucher_value BIGINT");
        jdbc.execute("ALTER TABLE tb_voucher_order ADD shop_id BIGINT");
        jdbc.execute("ALTER TABLE tb_voucher_order ADD shop_name VARCHAR(128)");
        jdbc.execute("ALTER TABLE tb_voucher_order ADD voucher_title VARCHAR(255)");
        jdbc.execute("ALTER TABLE tb_voucher_order ADD use_begin_time TIMESTAMP");
        jdbc.execute("ALTER TABLE tb_voucher_order ADD use_end_time TIMESTAMP");
        jdbc.execute("CREATE TABLE tb_shop(id BIGINT PRIMARY KEY,name VARCHAR(128))");
        jdbc.execute("CREATE TABLE tb_voucher(id BIGINT PRIMARY KEY,shop_id BIGINT,title VARCHAR(255),pay_value BIGINT,"
                + "actual_value BIGINT,status INT,use_begin_time TIMESTAMP,use_end_time TIMESTAMP)");
        jdbc.update("INSERT INTO tb_shop VALUES(1,'测试店铺')");
        jdbc.update("INSERT INTO tb_voucher VALUES(1,1,'测试券',9000,10000,1,CURRENT_TIMESTAMP,DATEADD('DAY',365,CURRENT_TIMESTAMP))");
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
        // 复用正式Outbox建表语句，H2只验证业务事务；完整MySQL迁移已经在第二步隔离库验证。
        String migration = new String(Files.readAllBytes(Paths.get("initdb/08-order-expire-outbox.sql")),
                StandardCharsets.UTF_8);
        int begin = migration.indexOf("CREATE TABLE IF NOT EXISTS tb_order_outbox");
        jdbc.execute(migration.substring(begin, migration.indexOf(";", begin)));
        MybatisConfiguration cfg = new MybatisConfiguration();
        cfg.setMapUnderscoreToCamelCase(true);
        cfg.addMapper(OrderReservationMapper.class);
        cfg.addMapper(VoucherOrderMapper.class);
        cfg.addMapper(VoucherMapper.class);
        cfg.addMapper(OrderOutboxMapper.class);
        cfg.addMapper(SeckillVoucherMapper.class);
        cfg.addMapper(MqConsumeLogMapper.class);
        MybatisSqlSessionFactoryBean factory = new MybatisSqlSessionFactoryBean();
        factory.setDataSource(source);
        factory.setConfiguration(cfg);
        SqlSessionTemplate template = new SqlSessionTemplate(factory.getObject());
        reservations = template.getMapper(OrderReservationMapper.class);
        orders = template.getMapper(VoucherOrderMapper.class);
        vouchers = template.getMapper(VoucherMapper.class);
        outbox = template.getMapper(OrderOutboxMapper.class);
        realStocks = template.getMapper(SeckillVoucherMapper.class);
        // 委托真实 Mapper，只在并发测试中插入一个可控暂停点，不替代数据库行为。
        stocks = mock(SeckillVoucherMapper.class, delegatesTo(realStocks));
        context.register(TxConfig.class);
        context.registerBean(DataSourceTransactionManager.class, () -> new DataSourceTransactionManager(source));
        context.registerBean(OrderReservationMapper.class, () -> reservations);
        context.registerBean(VoucherOrderMapper.class, () -> orders);
        context.registerBean(VoucherMapper.class, () -> vouchers);
        context.registerBean(SeckillVoucherMapper.class, () -> stocks);
        context.registerBean(MqConsumeLogMapper.class, () -> template.getMapper(MqConsumeLogMapper.class));
        context.registerBean(OrderOutboxMapper.class, () -> outbox);
        context.registerBean(OrderPipelineProperties.class, () -> properties);
        context.registerBean(OrderOutboxProperties.class, () -> outboxProperties);
        context.registerBean(Clock.class, () -> clock);
        context.registerBean(OrderReservationService.class);
        context.registerBean(OrderOutboxService.class);
        context.registerBean(OrderCloseService.class);
        context.refresh();
        service = context.getBean(OrderReservationService.class);
        outboxService = context.getBean(OrderOutboxService.class);
        closeService = context.getBean(OrderCloseService.class);
    }

    int stock() { return jdbc.queryForObject("SELECT stock FROM tb_seckill_voucher WHERE voucher_id=1", Integer.class); }
    int countOrders() { return jdbc.queryForObject("SELECT COUNT(*) FROM tb_voucher_order", Integer.class); }
    int countOutbox() { return jdbc.queryForObject("SELECT COUNT(*) FROM tb_order_outbox", Integer.class); }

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
