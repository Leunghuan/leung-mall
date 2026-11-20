package com.leung.order;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import com.leung.dto.MockPaymentRequest;
import com.leung.dto.PaymentResultDTO;
import com.leung.dto.mq.OrderCreatedMessage;
import com.leung.entity.PaymentRecord;
import com.leung.mapper.BusinessAuditMapper;
import com.leung.mapper.PaymentRecordMapper;
import com.leung.mapper.VoucherOrderMapper;
import com.leung.service.MockPaymentChannel;
import com.leung.service.MockPaymentService;
import org.junit.jupiter.api.*;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** H2中运行真实Mapper和事务；替身仅用于故意损坏回执/审计/最终条件更新。 */
class MockPaymentTest {
    private StageTwoDatabase db;
    private PaymentRecordMapper payments;
    private BusinessAuditMapper audits;
    private BusinessAuditMapper realAudits;
    private MockPaymentChannel channel;
    private MockPaymentService service;

    @BeforeEach void prepare() throws Exception {
        db = new StageTwoDatabase(); FinancialLedgerDatabase.applyH2Schema(db.jdbc);
        MybatisConfiguration cfg = new MybatisConfiguration(); cfg.setMapUnderscoreToCamelCase(true);
        cfg.addMapper(PaymentRecordMapper.class); cfg.addMapper(BusinessAuditMapper.class);
        MybatisSqlSessionFactoryBean factory = new MybatisSqlSessionFactoryBean(); factory.setDataSource(db.source); factory.setConfiguration(cfg);
        SqlSessionTemplate template = new SqlSessionTemplate(factory.getObject());
        payments = template.getMapper(PaymentRecordMapper.class);
        realAudits = template.getMapper(BusinessAuditMapper.class);
        audits = mock(BusinessAuditMapper.class,org.mockito.AdditionalAnswers.delegatesTo(realAudits));
        channel = spy(new MockPaymentChannel());
        service = service(db.orders);
    }
    @AfterEach void clean() throws Exception { if (db != null) db.close(); }
    private MockPaymentService service(VoucherOrderMapper orders) {
        return new MockPaymentService(orders,payments,audits,channel,
                new TransactionTemplate(new DataSourceTransactionManager(db.source)));
    }
    static MockPaymentRequest request(long id,String key) {
        MockPaymentRequest r = new MockPaymentRequest(); r.setOrderId(id); r.setRequestKey(key); return r;
    }
    private void create(long id) {
        long now=System.currentTimeMillis();
        db.service.create(OrderCreatedMessage.builder().orderId(id).userId(id).voucherId(1L).reservedAt(now).createTime(now).build());
        // 旧StageTwoDatabase的可调Clock固定UTC；本例验证数据库支付时钟，夹具期限按H2当前时间设置。
        db.jdbc.update("UPDATE tb_voucher_order SET create_time=CURRENT_TIMESTAMP,expire_at=DATEADD('MINUTE',15,CURRENT_TIMESTAMP) WHERE id=?",id);
    }
    private void rejected(int status, Runnable action) {
        assertEquals(status,assertThrows(ResponseStatusException.class,action::run).getStatus().value());
    }
    private int count(String table) { return db.jdbc.queryForObject("SELECT COUNT(*) FROM "+table,Integer.class); }

    @Test void successUsesFrozenLongAmountAndFutureUseWindowWithoutReturningStock() {
        db.jdbc.update("UPDATE tb_voucher SET pay_value=3000000000,actual_value=3000001000,use_begin_time=DATEADD('DAY',1,CURRENT_TIMESTAMP)");
        create(101);
        db.jdbc.update("UPDATE tb_voucher SET pay_value=1,title='已修改实时券'");
        PaymentResultDTO result = service.pay(101L,request(101,"req-101"));
        assertEquals("SUCCEEDED",result.getPaymentStatus()); assertEquals(Integer.valueOf(2),result.getOrderStatus());
        assertEquals(Long.valueOf(3000000000L),result.getAmount()); assertEquals("CNY",result.getCurrency());
        assertFalse(result.isReplayed()); assertNotNull(result.getPaidAt()); assertEquals(9,db.stock());
        assertEquals(Integer.valueOf(0),db.orders.selectById(101).getPayType());
        assertEquals(result.getPaidAt(),db.orders.selectById(101).getPayTime());
        assertEquals(result.getPaidAt(),payments.findByPayNo(result.getPayNo()).getCompletedAt());
        assertEquals(1,count("tb_business_audit"));
        assertEquals("USER",audits.findByEventId("PAYMENT_SUCCEEDED:"+result.getPayNo()).getOperatorType());
        assertEquals(Integer.valueOf(0),db.jdbc.queryForObject("SELECT COUNT(*) FROM tb_order_outbox WHERE event_type='REDIS_STOCK_RELEASE'",Integer.class));
    }

    @Test void sameKeyReturnsOriginalSuccessEvenAfterExpiryButDifferentContentOrNewKeyCannotPayAgain() {
        create(101); create(102);
        PaymentResultDTO first=service.pay(101L,request(101,"same"));
        db.jdbc.update("UPDATE tb_voucher_order SET expire_at=DATEADD('MINUTE',-1,CURRENT_TIMESTAMP),use_end_time=DATEADD('MINUTE',-1,CURRENT_TIMESTAMP) WHERE id=101");
        PaymentResultDTO repeated=service.pay(101L,request(101,"same"));
        assertTrue(repeated.isReplayed()); assertEquals(first.getPayNo(),repeated.getPayNo());
        assertEquals(first.getPaidAt(),repeated.getPaidAt()); assertEquals(1,count("tb_payment_record"));
        verify(channel,times(1)).pay(anyString(),anyLong());
        rejected(409,()->service.pay(101L,request(101,"new-key")));
        // 用户101的另一笔订单，故意复用原请求键，不得变成另一笔支付。
        db.jdbc.update("UPDATE tb_voucher_order SET user_id=101,voucher_id=2 WHERE id=102");
        rejected(409,()->service.pay(101L,request(102,"same")));
        assertEquals(Integer.valueOf(1),db.orders.selectById(102).getStatus());
        assertEquals(1,count("tb_business_audit"));
    }

    @Test void ownerAndArgumentsAreCheckedBeforeCreatingAnyLedger() {
        create(101);
        rejected(404,()->service.pay(102L,request(101,"foreign")));
        rejected(404,()->service.pay(101L,request(999,"missing")));
        rejected(401,()->service.pay(null,request(101,"auth")));
        for(String key:new String[]{"", "中文", "has space", new String(new char[65]).replace('\0','a')})
            rejected(400,()->service.pay(101L,request(101,key)));
        rejected(400,()->service.pay(101L,request(0,"id")));
        assertEquals(0,count("tb_payment_record")); verifyNoInteractions(channel);
    }

    @Test void expiredPaymentIsRejectedAndUnifiedCloseCanReturnStockOnlyOnce() {
        create(101);
        db.jdbc.update("UPDATE tb_voucher_order SET expire_at=DATEADD('SECOND',-1,CURRENT_TIMESTAMP) WHERE id=101");
        rejected(409,()->service.pay(101L,request(101,"expired")));
        assertEquals(Integer.valueOf(1),db.orders.selectById(101).getStatus());
        assertEquals(com.leung.dto.OrderCloseResult.CLOSED,db.closeService.closeExpiredOrder(101L));
        assertEquals(com.leung.dto.OrderCloseResult.ALREADY_CLOSED,db.closeService.closeExpiredOrder(101L));
        rejected(409,()->service.pay(101L,request(101,"closed")));
        assertEquals(10,db.stock()); assertEquals(0,count("tb_payment_record"));
    }

    @Test void incompleteSnapshotAndEndedUseWindowCannotBePaid() {
        create(101);
        db.jdbc.update("UPDATE tb_voucher_order SET snapshot_version=NULL WHERE id=101");
        rejected(409,()->service.pay(101L,request(101,"history")));
        db.jdbc.update("UPDATE tb_voucher_order SET snapshot_version=1,use_begin_time=DATEADD('DAY',-1,CURRENT_TIMESTAMP),use_end_time=DATEADD('SECOND',-1,CURRENT_TIMESTAMP) WHERE id=101");
        rejected(409,()->service.pay(101L,request(101,"ended-use")));
        assertEquals(0,count("tb_payment_record")); verifyNoInteractions(channel);
    }

    @Test void unknownRecordBlocksNewAttemptsAndDefiniteFailedAttemptCanBeRetriedWithNewKey() {
        create(101);
        PaymentRecord pending=FinancialLedgerTest.payment("OLD",101,101,"old").setAmount(9000L).setStatus("REVIEW");
        payments.insert(pending);
        rejected(409,()->service.pay(101L,request(101,"old")));
        rejected(409,()->service.pay(101L,request(101,"new")));
        verifyNoInteractions(channel);
        payments.updateById(pending.setStatus("FAILED"));
        assertEquals("FAILED",service.pay(101L,request(101,"old")).getPaymentStatus());
        assertEquals("SUCCEEDED",service.pay(101L,request(101,"new")).getPaymentStatus());
        assertEquals(2,count("tb_payment_record")); assertEquals(1,count("tb_business_audit"));
    }

    @Test void badReceiptRollsBackPendingAndLeavesOrderUnpaid() {
        create(101);
        doAnswer(call->new MockPaymentChannel.Receipt(call.getArgument(0),1L,"CNY","wrong"))
                .when(channel).pay(anyString(),anyLong());
        assertThrows(IllegalStateException.class,()->service.pay(101L,request(101,"bad-receipt")));
        assertEquals(0,count("tb_payment_record")); assertEquals(0,count("tb_business_audit"));
        assertEquals(Integer.valueOf(1),db.orders.selectById(101).getStatus()); assertNull(db.orders.selectById(101).getPayTime());
    }

    @Test void auditFailureRollsBackOrderAndLedgerAndSameRequestCanRecover() {
        create(101);
        doThrow(new IllegalStateException("审计存储故障")).when(audits).insert(any());
        assertThrows(IllegalStateException.class,()->service.pay(101L,request(101,"audit-retry")));
        assertEquals(0,count("tb_payment_record")); assertEquals(Integer.valueOf(1),db.orders.selectById(101).getStatus());
        assertNull(db.orders.selectById(101).getPayTime()); assertEquals(9,db.stock());
        doAnswer(call -> realAudits.insert(call.getArgument(0))).when(audits).insert(any());
        assertEquals("SUCCEEDED",service.pay(101L,request(101,"audit-retry")).getPaymentStatus());
        assertEquals(1,count("tb_payment_record")); assertEquals(1,count("tb_business_audit"));
    }

    @Test void finalSqlRejectionRollsBackTheNewPendingRecord() {
        create(101);
        VoucherOrderMapper mapper=mock(VoucherOrderMapper.class,org.mockito.AdditionalAnswers.delegatesTo(db.orders));
        doReturn(0).when(mapper).payUnexpired(anyLong(),anyLong(),anyLong());
        rejected(409,()->service(mapper).pay(101L,request(101,"late")));
        assertEquals(0,count("tb_payment_record")); assertEquals(0,count("tb_business_audit"));
        assertEquals(Integer.valueOf(1),db.orders.selectById(101).getStatus());
    }
}
