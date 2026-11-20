package com.leung.order;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import com.leung.dto.OrderCloseResult;
import com.leung.dto.PaymentResultDTO;
import com.leung.mapper.*;
import com.leung.service.MockPaymentChannel;
import com.leung.service.MockPaymentService;
import com.leung.service.OrderCloseService;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** 真实MySQL执行本次支付服务与原关单代理，验证同一行锁、数据库截止时间和整笔回滚。 */
@EnabledIfEnvironmentVariable(named = "STAGE4_PAYMENT_MYSQL", matches = "true")
class MockPaymentMySqlIntegrationTest {
    private static final long BASE = 700000000000029000L;
    private JdbcTemplate jdbc;
    private VoucherOrderMapper orders;
    private PaymentRecordMapper payments;
    private BusinessAuditMapper audits;
    private MockPaymentChannel channel;
    private SeckillVoucherMapper stocks;
    private SeckillVoucherMapper realStocks;
    private MockPaymentService pay;
    private OrderCloseService close;
    private AnnotationConfigApplicationContext context;

    @BeforeEach void connectOnlyToIsolatedDatabase() throws Exception {
        String url=System.getenv("STAGE6_MYSQL_URL"); assertNotNull(url);
        assertTrue(url.matches("jdbc:mysql://192\\.168\\.30\\.100:3306/leung_stock_step6_test_[0-9a-f]{12}\\?.*"));
        DriverManagerDataSource source=new DriverManagerDataSource(url,System.getenv("STAGE6_MYSQL_USER"),System.getenv("STAGE6_MYSQL_PASSWORD")) {
            @Override public Connection getConnection() throws SQLException {
                Connection c=super.getConnection();
                try(java.sql.Statement s=c.createStatement()) { s.execute("SET time_zone='+08:00'"); }
                return c;
            }
        };
        jdbc=new JdbcTemplate(source);
        MybatisConfiguration cfg=new MybatisConfiguration(); cfg.setMapUnderscoreToCamelCase(true);
        cfg.addMapper(VoucherOrderMapper.class); cfg.addMapper(PaymentRecordMapper.class);
        cfg.addMapper(BusinessAuditMapper.class); cfg.addMapper(SeckillVoucherMapper.class); cfg.addMapper(OrderOutboxMapper.class);
        MybatisSqlSessionFactoryBean factory=new MybatisSqlSessionFactoryBean(); factory.setDataSource(source); factory.setConfiguration(cfg);
        SqlSessionTemplate template=new SqlSessionTemplate(factory.getObject());
        orders=template.getMapper(VoucherOrderMapper.class); payments=template.getMapper(PaymentRecordMapper.class);
        audits=mock(BusinessAuditMapper.class,org.mockito.AdditionalAnswers.delegatesTo(template.getMapper(BusinessAuditMapper.class)));
        realStocks=template.getMapper(SeckillVoucherMapper.class);
        stocks=mock(SeckillVoucherMapper.class,org.mockito.AdditionalAnswers.delegatesTo(realStocks));
        channel=spy(new MockPaymentChannel());
        DataSourceTransactionManager manager=new DataSourceTransactionManager(source);
        pay=new MockPaymentService(orders,payments,audits,channel,new TransactionTemplate(manager));
        context=new AnnotationConfigApplicationContext(); context.register(StageTwoDatabase.TxConfig.class);
        context.registerBean(DataSourceTransactionManager.class,()->manager);
        context.registerBean(VoucherOrderMapper.class,()->orders); context.registerBean(SeckillVoucherMapper.class,()->stocks);
        context.registerBean(OrderOutboxMapper.class,()->template.getMapper(OrderOutboxMapper.class));
        context.registerBean(OrderCloseService.class); context.refresh(); close=context.getBean(OrderCloseService.class);
    }

    @AfterEach void cleanThisCaseOnly() {
        if(context!=null) context.close();
        if(jdbc==null) return;
        for(String table:new String[]{"tb_payment_record","tb_business_audit","tb_order_outbox"})
            jdbc.update("DELETE FROM "+table+" WHERE order_id BETWEEN ? AND ?",BASE,BASE+100);
        jdbc.update("DELETE FROM tb_voucher_order WHERE id BETWEEN ? AND ?",BASE,BASE+100);
        jdbc.update("DELETE FROM tb_seckill_voucher WHERE voucher_id BETWEEN ? AND ?",BASE,BASE+100);
    }

    private void seed(long id,int seconds) {
        jdbc.update("INSERT INTO tb_seckill_voucher(voucher_id,stock,begin_time,end_time) VALUES(?,9,NOW()-INTERVAL 1 HOUR,NOW()+INTERVAL 1 HOUR)",id);
        jdbc.update("INSERT INTO tb_voucher_order(id,user_id,voucher_id,status,snapshot_version,pay_amount,voucher_value,shop_id,shop_name,voucher_title,"
                +"use_begin_time,use_end_time,create_time,expire_at,update_time) VALUES(?,?,?,1,1,3000000000,3000001000,1,'支付测试店','支付测试券',"
                +"NOW()+INTERVAL 1 DAY,NOW()+INTERVAL 30 DAY,NOW(),TIMESTAMPADD(SECOND,?,NOW()),NOW())",id,id,id,seconds);
    }
    private int count(String table,long id) { return jdbc.queryForObject("SELECT COUNT(*) FROM "+table+" WHERE order_id=?",Integer.class,id); }
    private int stock(long id) { return jdbc.queryForObject("SELECT stock FROM tb_seckill_voucher WHERE voucher_id=?",Integer.class,id); }
    private void await(CountDownLatch latch) {
        try { assertTrue(latch.await(10,TimeUnit.SECONDS)); }
        catch(InterruptedException e) { Thread.currentThread().interrupt(); throw new IllegalStateException(e); }
    }
    private void waitUntilExpired(long id) throws Exception {
        long stop=System.nanoTime()+TimeUnit.SECONDS.toNanos(8);
        while(System.nanoTime()<stop) {
            if(jdbc.queryForObject("SELECT expire_at<=NOW() FROM tb_voucher_order WHERE id=?",Boolean.class,id)) return;
            Thread.sleep(30);
        }
        fail("隔离订单未到数据库截止时间");
    }

    @Test void concurrentSameAndDifferentRequestKeysCreateOnlyOnePaymentAndAudit() throws Exception {
        ExecutorService pool=Executors.newFixedThreadPool(4);
        try {
            for(boolean sameKey:new boolean[]{true,false}) {
                long id=BASE+(sameKey?1:2); seed(id,60); CountDownLatch start=new CountDownLatch(1);
                List<Future<Integer>> results=new ArrayList<>();
                for(int i=0;i<12;i++) {
                    final String key=sameKey?"same-key":"key-"+i;
                    results.add(pool.submit(()->{ start.await(); try { pay.pay(id,MockPaymentTest.request(id,key)); return 1; }
                        catch(ResponseStatusException e) { assertEquals(409,e.getStatus().value()); return 0; } }));
                }
                start.countDown(); int accepted=0;
                for(Future<Integer> r:results) accepted+=r.get(20,TimeUnit.SECONDS);
                assertEquals(sameKey?12:1,accepted); assertEquals(1,count("tb_payment_record",id));
                assertEquals(1,count("tb_business_audit",id)); assertEquals(9,stock(id));
                assertEquals(Integer.valueOf(2),orders.selectById(id).getStatus());
                assertEquals(OrderCloseResult.NOT_UNPAID,close.closeExpiredOrder(id));
            }
            verify(channel,times(2)).pay(anyString(),anyLong());
            System.out.println("[MOCK_PAYMENT_MYSQL_PASS] requests=12 workers=4 sameKeyReplay=true differentKeySingleWinner=true auditOnce=true");
        } finally { pool.shutdownNow(); assertTrue(pool.awaitTermination(10,TimeUnit.SECONDS)); }
    }

    @Test void paymentHoldingOrderLockWinsAndConcurrentCloseCannotReturnStock() throws Exception {
        long id=BASE+3; seed(id,60);
        CountDownLatch entered=new CountDownLatch(1),release=new CountDownLatch(1),closing=new CountDownLatch(1);
        doAnswer(call->{entered.countDown();await(release);return new MockPaymentChannel().pay(call.getArgument(0),call.getArgument(1));})
                .when(channel).pay(anyString(),anyLong());
        ExecutorService pool=Executors.newFixedThreadPool(2);
        try {
            Future<PaymentResultDTO> paid=pool.submit(()->pay.pay(id,MockPaymentTest.request(id,"pay-wins"))); await(entered);
            Future<OrderCloseResult> closed=pool.submit(()->{closing.countDown();return close.closeExpiredOrder(id);}); await(closing);
            assertThrows(TimeoutException.class,()->closed.get(100,TimeUnit.MILLISECONDS));
            release.countDown(); assertEquals("SUCCEEDED",paid.get(15,TimeUnit.SECONDS).getPaymentStatus());
            assertEquals(OrderCloseResult.NOT_UNPAID,closed.get(15,TimeUnit.SECONDS));
            assertEquals(9,stock(id)); assertEquals(0,count("tb_order_outbox",id));
            System.out.println("[MOCK_PAYMENT_MYSQL_PASS] paymentWins=true closeHasNoStockEffect=true");
        } finally { release.countDown(); pool.shutdownNow(); assertTrue(pool.awaitTermination(10,TimeUnit.SECONDS)); }
    }

    @Test void closeHoldingOrderLockWinsAndWaitingPaymentCreatesNoLedger() throws Exception {
        long id=BASE+4; seed(id,-1);
        CountDownLatch entered=new CountDownLatch(1),release=new CountDownLatch(1),paying=new CountDownLatch(1);
        doAnswer(call->{entered.countDown();await(release);return realStocks.update(call.getArgument(0),call.getArgument(1));})
                .when(stocks).update(isNull(),any(Wrapper.class));
        ExecutorService pool=Executors.newFixedThreadPool(2);
        try {
            Future<OrderCloseResult> closed=pool.submit(()->close.closeExpiredOrder(id)); await(entered);
            Future<?> paid=pool.submit(()->{paying.countDown(); assertEquals(409,assertThrows(ResponseStatusException.class,
                    ()->pay.pay(id,MockPaymentTest.request(id,"close-wins"))).getStatus().value());}); await(paying);
            assertThrows(TimeoutException.class,()->paid.get(100,TimeUnit.MILLISECONDS));
            release.countDown(); assertEquals(OrderCloseResult.CLOSED,closed.get(15,TimeUnit.SECONDS)); paid.get(15,TimeUnit.SECONDS);
            assertEquals(10,stock(id)); assertEquals(1,count("tb_order_outbox",id));
            assertEquals(0,count("tb_payment_record",id)); assertEquals(0,count("tb_business_audit",id));
            assertEquals(OrderCloseResult.ALREADY_CLOSED,close.closeExpiredOrder(id)); verifyNoInteractions(channel);
            System.out.println("[MOCK_PAYMENT_MYSQL_PASS] closeWins=true waitingPaymentRejected=true mysqlStockReturnedOnce=true");
        } finally { release.countDown(); pool.shutdownNow(); assertTrue(pool.awaitTermination(10,TimeUnit.SECONDS)); }
    }

    @Test void crossingDeadlineInsidePaymentRollsBackAndThenCloseSucceeds() throws Exception {
        long id=BASE+5; seed(id,2);
        doAnswer(call->{waitUntilExpired(id);return new MockPaymentChannel().pay(call.getArgument(0),call.getArgument(1));})
                .when(channel).pay(anyString(),anyLong());
        assertEquals(409,assertThrows(ResponseStatusException.class,()->pay.pay(id,MockPaymentTest.request(id,"cross-deadline"))).getStatus().value());
        verify(channel).pay(anyString(),anyLong());
        assertEquals(Integer.valueOf(1),orders.selectById(id).getStatus()); assertNull(orders.selectById(id).getPayTime());
        assertEquals(0,count("tb_payment_record",id)); assertEquals(0,count("tb_business_audit",id));
        assertEquals(OrderCloseResult.CLOSED,close.closeExpiredOrder(id)); assertEquals(10,stock(id));
        System.out.println("[MOCK_PAYMENT_MYSQL_PASS] dbDeadlineRecheckedAfterReceipt=true pendingRolledBack=true closeRecovered=true");
    }

    @Test void auditFailureRollsBackPaidStateAndRequestCanRetry() {
        long id=BASE+6; seed(id,60);
        doThrow(new IllegalStateException("审计存储故障")).when(audits).insert(any());
        assertThrows(IllegalStateException.class,()->pay.pay(id,MockPaymentTest.request(id,"audit-fault")));
        assertEquals(Integer.valueOf(1),orders.selectById(id).getStatus()); assertNull(orders.selectById(id).getPayTime());
        assertEquals(0,count("tb_payment_record",id)); assertEquals(0,count("tb_business_audit",id)); assertEquals(9,stock(id));
        reset(audits); // 清掉故障注入，默认Answer仍委托真实Mapper。
        assertEquals("SUCCEEDED",pay.pay(id,MockPaymentTest.request(id,"audit-fault")).getPaymentStatus());
        assertEquals(1,count("tb_payment_record",id)); assertEquals(1,count("tb_business_audit",id));
        System.out.println("[MOCK_PAYMENT_MYSQL_PASS] auditFailureRollsBackOrderAndLedger=true sameRequestRecovered=true");
    }
}
