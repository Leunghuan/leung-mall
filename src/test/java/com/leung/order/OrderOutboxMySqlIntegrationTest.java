package com.leung.order;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import com.leung.config.OrderOutboxProperties;
import com.leung.entity.OrderOutbox;
import com.leung.mapper.OrderOutboxMapper;
import com.leung.service.OrderOutboxService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.*;
import static org.junit.jupiter.api.Assertions.*;

/** 只允许外部验收工具创建的隔离库，使用真实MySQL和MBPlus验证租约SQL，不连接业务库。 */
@EnabledIfEnvironmentVariable(named = "STAGE3_MYSQL_URL", matches = ".+")
class OrderOutboxMySqlIntegrationTest {
    @Test void mysqlAtomicClaimsFencingRetryAndExhaustedRecovery() throws Exception {
        String url = System.getenv("STAGE3_MYSQL_URL");
        assertTrue(url.matches("jdbc:mysql://192\\.168\\.30\\.100:3306/leung_outbox_step4_test_[0-9a-f]{12}\\?.*"));
        DriverManagerDataSource source = new DriverManagerDataSource(url,
                System.getenv("STAGE3_MYSQL_USER"), System.getenv("STAGE3_MYSQL_PASSWORD")) {
            @Override public Connection getConnection() throws SQLException {
                Connection connection = super.getConnection();
                try (java.sql.Statement statement = connection.createStatement()) {
                    statement.execute("SET time_zone='+08:00'");
                }
                return connection;
            }
        };
        JdbcTemplate jdbc = new JdbcTemplate(source);
        String migration = new String(Files.readAllBytes(Paths.get("initdb/08-order-expire-outbox.sql")), StandardCharsets.UTF_8);
        int begin = migration.indexOf("CREATE TABLE IF NOT EXISTS tb_order_outbox");
        jdbc.execute(migration.substring(begin, migration.indexOf(";", begin)));
        MybatisConfiguration configuration = new MybatisConfiguration();
        configuration.setMapUnderscoreToCamelCase(true);
        configuration.addMapper(OrderOutboxMapper.class);
        MybatisSqlSessionFactoryBean factory = new MybatisSqlSessionFactoryBean();
        factory.setDataSource(source); factory.setConfiguration(configuration);
        OrderOutboxMapper mapper = new SqlSessionTemplate(factory.getObject()).getMapper(OrderOutboxMapper.class);
        OrderOutboxProperties properties = new OrderOutboxProperties();
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.register(StageTwoDatabase.TxConfig.class);
            context.registerBean(DataSourceTransactionManager.class, () -> new DataSourceTransactionManager(source));
            context.registerBean(OrderOutboxMapper.class, () -> mapper);
            context.registerBean(OrderOutboxProperties.class, () -> properties);
            context.registerBean(OrderOutboxService.class);
            context.refresh();
            OrderOutboxService service = context.getBean(OrderOutboxService.class);
            OrderOutbox event = OrderOutboxRelayTest.event(101); mapper.insert(event);
            ExecutorService pool = Executors.newFixedThreadPool(4);
            List<OrderOutbox> owners = new ArrayList<>();
            try {
                List<Callable<OrderOutbox>> jobs = new ArrayList<>();
                for (int i = 0; i < 12; i++) jobs.add(() -> service.claim(event.getId()));
                for (Future<OrderOutbox> future : pool.invokeAll(jobs)) {
                    OrderOutbox claimed = future.get(10, TimeUnit.SECONDS);
                    if (claimed != null) owners.add(claimed);
                }
            } finally { pool.shutdownNow(); }
            assertEquals(1, owners.size());
            OrderOutbox old = owners.get(0);
            jdbc.update("UPDATE tb_order_outbox SET lease_until=NOW()-INTERVAL 1 SECOND WHERE id=?", event.getId());
            OrderOutbox newer = service.claim(event.getId());
            assertNotNull(newer);
            assertFalse(service.succeed(old));
            assertFalse(service.failed(old, new RuntimeException()));
            assertTrue(service.failed(newer, new IllegalStateException()));
            assertEquals(OrderOutbox.PENDING, mapper.selectById(event.getId()).getStatus());
            assertTrue(service.candidates().isEmpty());
            jdbc.update("UPDATE tb_order_outbox SET next_retry_at=NOW()-INTERVAL 1 SECOND WHERE id=?", event.getId());
            OrderOutbox retry = service.claim(event.getId());
            assertTrue(service.succeed(retry));
            assertEquals(OrderOutbox.SUCCEEDED, mapper.selectById(event.getId()).getStatus());
            assertEquals(event.getDeliverAt(), mapper.selectById(event.getId()).getDeliverAt());
            properties.setMaxAttempts(1);
            OrderOutbox exhausted = OrderOutboxRelayTest.event(102); mapper.insert(exhausted);
            assertNotNull(service.claim(exhausted.getId()));
            jdbc.update("UPDATE tb_order_outbox SET lease_until=NOW()-INTERVAL 1 SECOND WHERE id=?", exhausted.getId());
            assertNull(service.claim(exhausted.getId()));
            assertEquals(OrderOutbox.FAILED, mapper.selectById(exhausted.getId()).getStatus());
            System.out.println("[OUTBOX_MYSQL_PASS] MySQL并发领取、旧租约隔离、退避、成功回写与耗尽恢复均通过");
        }
    }
}
