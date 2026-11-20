package com.leung.order;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import com.leung.config.OrderOutboxProperties;
import com.leung.config.OrderPipelineProperties;
import com.leung.dto.OrderResultDTO;
import com.leung.dto.mq.OrderCreatedMessage;
import com.leung.entity.VoucherOrder;
import com.leung.mapper.*;
import com.leung.service.*;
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
import java.time.Clock;
import java.time.ZoneId;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

/** 真实MySQL验证金额精度、联查快照、旧记录只读和事件写失败后的整笔回滚。 */
@EnabledIfEnvironmentVariable(named = "STAGE4_SNAPSHOT_MYSQL", matches = "true")
class OrderSnapshotMySqlIntegrationTest {
    @Test void nativeMySqlSnapshotIsFrozenAtomicAndHistoricalValuesStayUnknown() throws Exception {
        String url = System.getenv("STAGE6_MYSQL_URL");
        assertTrue(url.matches("jdbc:mysql://192\\.168\\.30\\.100:3306/leung_stock_step6_test_[0-9a-f]{12}\\?.*"));
        DriverManagerDataSource source = new DriverManagerDataSource(url, System.getenv("STAGE6_MYSQL_USER"), System.getenv("STAGE6_MYSQL_PASSWORD")) {
            @Override public Connection getConnection() throws SQLException {
                Connection c = super.getConnection();
                try (java.sql.Statement statement = c.createStatement()) { statement.execute("SET time_zone='+08:00'"); }
                return c;
            }
        };
        JdbcTemplate jdbc = new JdbcTemplate(source);
        MybatisConfiguration cfg = new MybatisConfiguration(); cfg.setMapUnderscoreToCamelCase(true);
        cfg.addMapper(VoucherOrderMapper.class); cfg.addMapper(VoucherMapper.class);
        cfg.addMapper(OrderReservationMapper.class); cfg.addMapper(SeckillVoucherMapper.class);
        cfg.addMapper(OrderOutboxMapper.class); cfg.addMapper(MqConsumeLogMapper.class);
        MybatisSqlSessionFactoryBean factory = new MybatisSqlSessionFactoryBean(); factory.setDataSource(source); factory.setConfiguration(cfg);
        SqlSessionTemplate template = new SqlSessionTemplate(factory.getObject());
        long id = 700000000000009001L;
        try (AnnotationConfigApplicationContext ctx = new AnnotationConfigApplicationContext()) {
            ctx.register(StageTwoDatabase.TxConfig.class);
            ctx.registerBean(DataSourceTransactionManager.class, () -> new DataSourceTransactionManager(source));
            ctx.registerBean(VoucherOrderMapper.class, () -> template.getMapper(VoucherOrderMapper.class));
            ctx.registerBean(VoucherMapper.class, () -> template.getMapper(VoucherMapper.class));
            ctx.registerBean(OrderReservationMapper.class, () -> template.getMapper(OrderReservationMapper.class));
            ctx.registerBean(SeckillVoucherMapper.class, () -> template.getMapper(SeckillVoucherMapper.class));
            ctx.registerBean(OrderOutboxMapper.class, () -> template.getMapper(OrderOutboxMapper.class));
            ctx.registerBean(MqConsumeLogMapper.class, () -> template.getMapper(MqConsumeLogMapper.class));
            ctx.registerBean(OrderPipelineProperties.class); ctx.registerBean(OrderOutboxProperties.class);
            ctx.registerBean(Clock.class, () -> Clock.system(ZoneId.of("Asia/Shanghai")));
            ctx.registerBean(OrderReservationService.class); ctx.refresh();
            jdbc.update("INSERT INTO tb_shop(id,name,type_id,images,address,x,y,sold,comments,score) VALUES(9090,'原店名',1,'test','test',0,0,0,0,50)");
            jdbc.update("INSERT INTO tb_voucher(id,shop_id,title,pay_value,actual_value,type,status,use_begin_time,use_end_time)"
                    + " VALUES(9090,9090,'原券名',3000000000,3000001000,1,1,NOW()+INTERVAL 1 DAY,NOW()+INTERVAL 30 DAY)");
            jdbc.update("INSERT INTO tb_seckill_voucher(voucher_id,stock,begin_time,end_time) VALUES(9090,5,NOW()-INTERVAL 1 HOUR,NOW()+INTERVAL 1 HOUR)");
            OrderReservationService service = ctx.getBean(OrderReservationService.class);
            VoucherOrderMapper orders = ctx.getBean(VoucherOrderMapper.class);
            service.create(message(id));
            VoucherOrder frozen = orders.selectById(id);
            assertTrue(frozen.hasCompleteSnapshot()); assertEquals(Long.valueOf(3000000000L), frozen.getPayAmount());
            assertEquals(Long.valueOf(9090), frozen.getShopId()); assertEquals("原店名", frozen.getShopName());
            assertEquals(frozen.getCreateTime().plusMinutes(15), frozen.getExpireAt());
            jdbc.update("UPDATE tb_voucher SET pay_value=5000,title='新券名',use_end_time=NOW()+INTERVAL 60 DAY WHERE id=9090");
            jdbc.update("UPDATE tb_shop SET name='新店名' WHERE id=9090");
            service.create(message(id));
            OrderResultService query = new OrderResultService(ctx.getBean(OrderReservationMapper.class), orders, mock(RedisReservationStore.class));
            OrderResultDTO result = query.find(id, id);
            assertEquals(frozen.getPayAmount(), result.getPayAmount()); assertEquals("原店名", result.getShopName());
            assertEquals(frozen.getUseEndTime(), result.getUseEndTime()); assertTrue(result.isSnapshotComplete());
            jdbc.update("INSERT INTO tb_order_outbox(event_id,event_type,order_id,payload,status,next_retry_at) VALUES(?, 'ORDER_TIMEOUT_CHECK', ?, '{}', 'PENDING', NOW())", "ORDER_TIMEOUT_CHECK:"+(id+1), id+1);
            assertThrows(DuplicateKeyException.class, () -> service.create(message(id+1)));
            assertNull(orders.selectById(id+1));
            assertEquals(Integer.valueOf(4), jdbc.queryForObject("SELECT stock FROM tb_seckill_voucher WHERE voucher_id=9090", Integer.class));
            jdbc.update("DELETE FROM tb_order_outbox WHERE order_id=?", id+1);
            service.create(message(id+1)); assertEquals(Long.valueOf(5000), orders.selectById(id+1).getPayAmount());
            jdbc.update("INSERT INTO tb_voucher_order(id,user_id,voucher_id,status) VALUES(?,?,9090,4)", id+2, id+2);
            assertFalse(query.find(id+2,id+2).isSnapshotComplete()); assertNull(query.find(id+2,id+2).getPayAmount());
            System.out.println("[ORDER_SNAPSHOT_MYSQL_PASS] frozen=true longCents=true rollback=true historicalUnknown=true");
        } finally {
            // 隔离库被多项测试复用，仅清理本例固定范围，不能影响其他测试的库存和任务。
            jdbc.update("DELETE FROM tb_order_outbox WHERE order_id BETWEEN ? AND ?", id, id+2);
            jdbc.update("DELETE FROM tb_mq_consume_log WHERE msg_id IN (?,?)", String.valueOf(id), String.valueOf(id+1));
            jdbc.update("DELETE FROM tb_order_reservation WHERE order_id BETWEEN ? AND ?", id, id+2);
            jdbc.update("DELETE FROM tb_voucher_order WHERE id BETWEEN ? AND ?", id, id+2);
            jdbc.update("DELETE FROM tb_seckill_voucher WHERE voucher_id=9090");
            jdbc.update("DELETE FROM tb_voucher WHERE id=9090"); jdbc.update("DELETE FROM tb_shop WHERE id=9090");
        }
    }
    private OrderCreatedMessage message(long id) {
        long now = System.currentTimeMillis();
        return OrderCreatedMessage.builder().orderId(id).userId(id).voucherId(9090L).reservedAt(now).createTime(now).build();
    }
}
