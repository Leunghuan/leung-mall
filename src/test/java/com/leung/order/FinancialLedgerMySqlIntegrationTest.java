package com.leung.order;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import com.leung.entity.PaymentRecord;
import com.leung.entity.RefundRecord;
import com.leung.mapper.BusinessAuditMapper;
import com.leung.mapper.PaymentRecordMapper;
import com.leung.mapper.RefundRecordMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.*;
import static com.leung.order.FinancialLedgerTest.*;
import static org.junit.jupiter.api.Assertions.*;

/** 原版MySQL生成列、大小写唯一键、并发约束和事务验收；不执行支付或操作业务订单。 */
@EnabledIfEnvironmentVariable(named = "STAGE4_LEDGER_MYSQL", matches = "true")
class FinancialLedgerMySqlIntegrationTest {
    private static final long ORDER = 700000000000019001L;
    private JdbcTemplate jdbc;
    private PaymentRecordMapper payments;
    private RefundRecordMapper refunds;
    private BusinessAuditMapper audits;
    private TransactionTemplate transaction;

    @BeforeEach void connectOnlyToIsolatedDatabase() throws Exception {
        String url = System.getenv("STAGE6_MYSQL_URL");
        assertNotNull(url);
        assertTrue(url.matches("jdbc:mysql://192\\.168\\.30\\.100:3306/leung_stock_step6_test_[0-9a-f]{12}\\?.*"));
        DriverManagerDataSource source = new DriverManagerDataSource(url,
                System.getenv("STAGE6_MYSQL_USER"), System.getenv("STAGE6_MYSQL_PASSWORD"));
        jdbc = new JdbcTemplate(source);
        transaction = new TransactionTemplate(new DataSourceTransactionManager(source));
        MybatisConfiguration cfg = new MybatisConfiguration(); cfg.setMapUnderscoreToCamelCase(true);
        cfg.addMapper(PaymentRecordMapper.class); cfg.addMapper(RefundRecordMapper.class); cfg.addMapper(BusinessAuditMapper.class);
        MybatisSqlSessionFactoryBean factory = new MybatisSqlSessionFactoryBean();
        factory.setDataSource(source); factory.setConfiguration(cfg);
        SqlSessionTemplate template = new SqlSessionTemplate(factory.getObject());
        payments = template.getMapper(PaymentRecordMapper.class); refunds = template.getMapper(RefundRecordMapper.class);
        audits = template.getMapper(BusinessAuditMapper.class);
    }

    @AfterEach void cleanOnlyThisCase() {
        if (jdbc == null) return;
        for (String table : new String[]{"tb_payment_record", "tb_refund_record", "tb_business_audit"})
            jdbc.update("DELETE FROM " + table + " WHERE order_id BETWEEN ? AND ?", ORDER, ORDER + 20);
    }

    @Test void nativeConstraintsMappingAndAtomicAuditAreEffective() {
        PaymentRecord first = payment("NATIVE-PAY", ORDER, 41, "native-key"); payments.insert(first);
        PaymentRecord stored = payments.findByRequestKey(41L, "native-key");
        assertEquals(first.getId(), stored.getId()); assertEquals(Long.valueOf(3000000000L), stored.getAmount());
        assertEquals("MOCK", stored.getChannel()); assertEquals("PENDING", stored.getStatus());
        assertNotNull(stored.getCreateTime()); assertNull(stored.getChannelTradeNo());
        assertThrows(DuplicateKeyException.class, () -> payments.insert(payment("NATIVE-PAY", ORDER+1,42,"new")));
        assertThrows(DuplicateKeyException.class, () -> payments.insert(payment("OTHER", ORDER+1,41,"native-key")));
        // ASCII二进制排序规则区分大小写；多个未知渠道交易号NULL可以同时存在。
        payments.insert(payment("native-pay", ORDER+1,41,"NATIVE-KEY").setChannelTradeNo("channel-1"));
        assertThrows(DuplicateKeyException.class, () -> payments.insert(payment("DUP-CHANNEL",ORDER+2,42,"k2").setChannelTradeNo("channel-1")));
        payments.updateById(first.setStatus("REVIEW"));
        assertThrows(DuplicateKeyException.class, () -> payments.insert(payment("RETRY",ORDER,41,"retry")));
        payments.updateById(first.setStatus("FAILED"));
        PaymentRecord retry = payment("RETRY",ORDER,41,"retry"); payments.insert(retry);
        payments.updateById(retry.setStatus("SUCCEEDED"));
        assertThrows(DuplicateKeyException.class, () -> payments.updateById(first.setStatus("SUCCEEDED")));
        RefundRecord refund = refund("NATIVE-REF",ORDER,41,"native-key").setPayNo("RETRY"); refunds.insert(refund);
        assertNotNull(refunds.findByRefundNo("NATIVE-REF").getNextRetryAt());
        assertEquals(Integer.valueOf(0), refunds.findByRefundNo("NATIVE-REF").getAttempts());
        assertThrows(DuplicateKeyException.class, () -> refunds.insert(refund("NATIVE-REF",ORDER+2,42,"r2")));
        assertThrows(DuplicateKeyException.class, () -> refunds.insert(refund("REQ-REF",ORDER+2,41,"native-key")));
        refunds.updateById(refund.setStatus("REVIEW"));
        assertThrows(DuplicateKeyException.class, () -> refunds.insert(refund("REF-RETRY",ORDER,41,"r-retry")));
        refunds.updateById(refund.setStatus("FAILED"));
        RefundRecord next = refund("REF-RETRY",ORDER,41,"r-retry"); refunds.insert(next);
        refunds.updateById(next.setStatus("SUCCEEDED").setChannelRefundNo("refund-channel-1"));
        assertThrows(DuplicateKeyException.class, () -> refunds.insert(refund("REF-THIRD",ORDER,41,"r-third")));
        assertThrows(DuplicateKeyException.class, () -> refunds.insert(refund("REF-CHANNEL",ORDER+2,42,"rc").setChannelRefundNo("refund-channel-1")));
        assertThrows(DataAccessException.class, () -> payments.insert(payment("BAD-AMOUNT",ORDER+2,42,"bad").setAmount(0L)));
        assertThrows(DataAccessException.class, () -> refunds.insert(refund("BAD-LEASE",ORDER+2,42,"bad-lease").setLeaseOwner("half")));
        assertThrows(DataAccessException.class, () -> audits.insert(audit("BAD-ACTOR",ORDER+2).setOperatorType("USER")));
        assertThrows(DataAccessException.class, () -> payments.insert(payment("BAD-STATE",ORDER+2,42,"bad-state").setStatus("pending")));
        assertNull(payments.findByPayNo("BAD-AMOUNT")); assertNull(refunds.findByRefundNo("BAD-LEASE"));
        assertNull(audits.findByEventId("BAD-ACTOR"));
        audits.insert(audit("NATIVE-EXISTING",ORDER));
        assertThrows(DuplicateKeyException.class, () -> transaction.execute(status -> {
            payments.insert(payment("TX-PAY",ORDER+3,43,"tx-pay"));
            refunds.insert(refund("TX-REF",ORDER+3,43,"tx-ref"));
            audits.insert(audit("NATIVE-EXISTING",ORDER+3)); return null;
        }));
        assertNull(payments.findByPayNo("TX-PAY")); assertNull(refunds.findByRefundNo("TX-REF"));
        transaction.execute(status -> {
            payments.insert(payment("TX-PAY",ORDER+3,43,"tx-pay"));
            refunds.insert(refund("TX-REF",ORDER+3,43,"tx-ref"));
            audits.insert(audit("NATIVE-TX",ORDER+3)); return null;
        });
        assertNotNull(payments.findByPayNo("TX-PAY")); assertNotNull(audits.findByEventId("NATIVE-TX"));
        System.out.println("[FINANCIAL_LEDGER_MYSQL_PASS] longCents=true nativeConstraints=true generatedGuard=true atomicAudit=true");
    }

    @Test void concurrentDifferentRequestsHaveOnlyOneActivePaymentAndRefund() throws Exception {
        ExecutorService workers = Executors.newFixedThreadPool(4);
        try {
            assertEquals(1, compete(workers, false));
            assertEquals(1, compete(workers, true));
            assertEquals(Integer.valueOf(1), jdbc.queryForObject("SELECT COUNT(*) FROM tb_payment_record WHERE order_id=?",Integer.class,ORDER));
            assertEquals(Integer.valueOf(1), jdbc.queryForObject("SELECT COUNT(*) FROM tb_refund_record WHERE order_id=?",Integer.class,ORDER));
            System.out.println("[FINANCIAL_LEDGER_MYSQL_PASS] concurrentRequests=12 workers=4 paymentWinners=1 refundWinners=1");
        } finally {
            workers.shutdownNow(); assertTrue(workers.awaitTermination(10,TimeUnit.SECONDS));
        }
    }

    private int compete(ExecutorService workers, boolean refund) throws Exception {
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Integer>> results = new ArrayList<>();
        for (int i=0; i<12; i++) {
            final int request = i;
            results.add(workers.submit(() -> {
                start.await();
                try {
                    if (refund) refunds.insert(refund("RACE-REF-"+request,ORDER,41,"race-r-"+request));
                    else payments.insert(payment("RACE-PAY-"+request,ORDER,41,"race-p-"+request));
                    return 1;
                } catch (DuplicateKeyException expected) { return 0; }
            }));
        }
        start.countDown(); int winners=0;
        for (Future<Integer> result : results) winners += result.get(30,TimeUnit.SECONDS);
        return winners;
    }
}
