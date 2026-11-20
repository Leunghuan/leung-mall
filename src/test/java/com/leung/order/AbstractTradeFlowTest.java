package com.leung.order;
import com.leung.dto.*;
import com.leung.entity.RefundRecord;
import com.leung.service.MockRefundChannel;
import org.junit.jupiter.api.*;
import org.springframework.web.server.ResponseStatusException;
import java.util.*;
import java.util.concurrent.*;
import static com.leung.order.TradeDatabase.BASE;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

/** 相同业务断言复用到H2与原生MySQL，JDBC仅用于夹具和故障条件。 */
abstract class AbstractTradeFlowTest {
    TradeDatabase db;
    abstract boolean nativeMySql();
    @BeforeEach void prepare() throws Exception { db=new TradeDatabase(nativeMySql()); }
    @AfterEach void clean() throws Exception { if(db!=null)db.close(); }
    RefundRequest req(String key){RefundRequest r=new RefundRequest();r.setRequestKey(key);r.setReason("未核销申请全额退款");return r;}
    RefundResultDTO apply(long id){return db.refund.request(id,id,req("refund-"+id));}
    void conflict(Runnable r){assertEquals(409,assertThrows(ResponseStatusException.class,r::run).getStatus().value());}

    @Test void redeemIsIdempotentAuditedAndRejectsRefund() {
        long id=BASE+1;db.paid(id);
        assertEquals(Integer.valueOf(3),db.redeem.redeem(id).getStatus());
        java.time.LocalDateTime used=db.orders.selectById(id).getUseTime();
        assertEquals(used,db.redeem.redeem(id).getUseTime());
        assertEquals(2,db.count("tb_business_audit",id));assertEquals(9,db.stock(id));
        conflict(()->apply(id));assertEquals(0,db.count("tb_refund_record",id));
    }
    @Test void useWindowIsDatabaseEnforcedAndAuditFailureRollsBackRedeem() {
        long id=BASE+2;db.paid(id);
        db.jdbc.update("UPDATE tb_voucher_order SET use_begin_time=TIMESTAMPADD(HOUR,1,CURRENT_TIMESTAMP) WHERE id=?",id);
        conflict(()->db.redeem.redeem(id));
        db.jdbc.update("UPDATE tb_voucher_order SET use_begin_time=TIMESTAMPADD(HOUR,-2,CURRENT_TIMESTAMP),use_end_time=CURRENT_TIMESTAMP WHERE id=?",id);
        conflict(()->db.redeem.redeem(id));
        db.jdbc.update("UPDATE tb_voucher_order SET use_end_time=TIMESTAMPADD(DAY,1,CURRENT_TIMESTAMP) WHERE id=?",id);
        doThrow(new IllegalStateException("审计故障")).when(db.audits).insert(any());
        assertThrows(IllegalStateException.class,()->db.redeem.redeem(id));
        assertEquals(Integer.valueOf(2),db.orders.selectById(id).getStatus());assertNull(db.orders.selectById(id).getUseTime());
    }
    @Test void fullRefundIsDurableIdempotentAndReturnsStockOnlyOnce() {
        long id=BASE+3;db.paid(id);RefundResultDTO accepted=apply(id);
        assertEquals("PENDING",accepted.getRefundStatus());assertEquals(Integer.valueOf(5),accepted.getOrderStatus());
        assertEquals(Long.valueOf(3000000000L),accepted.getAmount());assertEquals(9,db.stock(id));
        assertEquals(accepted.getRefundNo(),apply(id).getRefundNo());conflict(()->db.refund.request(id,id,req("new-key")));
        db.task.runOnce();assertEquals("SUCCEEDED",db.refund.query(id,id).getRefundStatus());
        assertEquals(Integer.valueOf(6),db.orders.selectById(id).getStatus());assertEquals(10,db.stock(id));
        assertEquals(1,db.count("tb_order_outbox",id));assertEquals(1,db.count("tb_refund_record",id));
        db.task.runOnce();assertEquals(10,db.stock(id));assertEquals(3,db.count("tb_business_audit",id));
        assertEquals(Integer.valueOf(6),apply(id).getOrderStatus());conflict(()->db.redeem.redeem(id));
    }
    @Test void ownerAndRequestContentAndMissingPaidProofAreRejected() {
        long id=BASE+4;db.paid(id);
        assertEquals(404,assertThrows(ResponseStatusException.class,()->db.refund.request(id+1,id,req("foreign"))).getStatus().value());
        apply(id);RefundRequest changed=req("refund-"+id);changed.setReason("不同请求内容");
        conflict(()->db.refund.request(id,id,changed));
        long other=BASE+5;db.paid(other);db.jdbc.update("UPDATE tb_payment_record SET status='FAILED' WHERE order_id=?",other);
        conflict(()->apply(other));assertEquals(Integer.valueOf(2),db.orders.selectById(other).getStatus());
    }
    @Test void definiteRejectionRestoresPaidAndAllowsNewAttempt() {
        long id=BASE+6;db.paid(id);apply(id);
        doAnswer(call->{RefundRecord r=call.getArgument(0);return new MockRefundChannel.Receipt(r.getRefundNo(),r.getPayNo(),r.getAmount(),"CNY",false,null);})
                .when(db.channel).refund(any());
        db.task.runOnce();assertEquals("FAILED",db.refund.query(id,id).getRefundStatus());
        assertEquals(Integer.valueOf(2),db.orders.selectById(id).getStatus());assertEquals(9,db.stock(id));assertEquals(0,db.count("tb_order_outbox",id));
        reset(db.channel);db.refund.request(id,id,req("retry-definite-failure"));db.task.runOnce();
        assertEquals("SUCCEEDED",db.refund.query(id,id).getRefundStatus());assertEquals(10,db.stock(id));assertEquals(2,db.count("tb_refund_record",id));
    }
    @Test void unknownResultsRemainRefundingAndAdminResumesSameNumber() {
        long id=BASE+7;db.paid(id);String no=apply(id).getRefundNo();db.props.setMaxAttempts(2);
        doThrow(new IllegalStateException("渠道响应超时")).when(db.channel).refund(any());
        db.task.runOnce();assertEquals("PENDING",db.refund.query(id,id).getRefundStatus());
        db.due();db.task.runOnce();assertEquals("REVIEW",db.refund.query(id,id).getRefundStatus());
        assertEquals(Integer.valueOf(5),db.orders.selectById(id).getStatus());assertEquals(9,db.stock(id));conflict(()->db.refund.request(id,id,req("new")));
        assertEquals(no,db.refund.resume(no,99L).getRefundNo());reset(db.channel);db.task.runOnce();
        assertEquals("SUCCEEDED",db.refund.query(id,id).getRefundStatus());assertEquals(no,db.refund.query(id,id).getRefundNo());
        assertEquals(1,db.count("tb_refund_record",id));assertEquals(10,db.stock(id));
    }
    @Test void expiredLeaseIsReclaimedAndOldOwnerCannotFinishOrRetry() {
        long id=BASE+8;db.paid(id);apply(id);Long key=db.refunds.latestForOrder(id).getId();
        RefundRecord old=db.refund.claim(key);assertNotNull(old);
        db.jdbc.update("UPDATE tb_refund_record SET lease_until=TIMESTAMPADD(SECOND,-1,CURRENT_TIMESTAMP) WHERE id=?",key);
        RefundRecord fresh=db.refund.claim(key);assertNotNull(fresh);assertNotEquals(old.getLeaseOwner(),fresh.getLeaseOwner());
        assertFalse(db.refund.complete(old,db.channel.refund(old)));assertFalse(db.refund.retry(old,new IllegalStateException()));
        assertTrue(db.refund.complete(fresh,db.channel.refund(fresh)));assertFalse(db.refund.complete(fresh,db.channel.refund(fresh)));
        assertEquals(10,db.stock(id));assertEquals(1,db.count("tb_order_outbox",id));
    }
    @Test void outboxFailureRollsBackRefundInventoryAndCanRecoverSameRefund() {
        long id=BASE+9;db.paid(id);String no=apply(id).getRefundNo();
        doThrow(new IllegalStateException("数据库写事件故障")).when(db.outbox).insert(any());
        db.task.runOnce();assertEquals(Integer.valueOf(5),db.orders.selectById(id).getStatus());assertEquals(9,db.stock(id));
        assertEquals("PENDING",db.refund.query(id,id).getRefundStatus());assertEquals(0,db.count("tb_order_outbox",id));
        reset(db.outbox);db.due();db.task.runOnce();
        assertEquals(no,db.refund.query(id,id).getRefundNo());assertEquals("SUCCEEDED",db.refund.query(id,id).getRefundStatus());assertEquals(10,db.stock(id));
    }
    @Test void parallelClaimHasOneWinnerAndRedeemVersusRefundHasOneBusinessWinner() throws Exception {
        ExecutorService pool=Executors.newFixedThreadPool(4);
        try {
            long id=BASE+10;db.paid(id);apply(id);Long key=db.refunds.latestForOrder(id).getId();
            List<Future<RefundRecord>> claimed=new ArrayList<>();CountDownLatch begin=new CountDownLatch(1);
            for(int i=0;i<8;i++)claimed.add(pool.submit(()->{begin.await();return db.refund.claim(key);}));
            begin.countDown();int winners=0;for(Future<RefundRecord> f:claimed)if(f.get(15,TimeUnit.SECONDS)!=null)winners++;
            assertEquals(1,winners);
            for(int i=20;i<24;i++) {
                long order=BASE+i;db.paid(order);CountDownLatch start=new CountDownLatch(1);
                Future<Boolean> used=pool.submit(()->{start.await();try{db.redeem.redeem(order);return true;}catch(ResponseStatusException e){assertEquals(409,e.getStatus().value());return false;}});
                Future<Boolean> returned=pool.submit(()->{start.await();try{apply(order);return true;}catch(ResponseStatusException e){assertEquals(409,e.getStatus().value());return false;}});
                start.countDown();assertNotEquals(used.get(15,TimeUnit.SECONDS),returned.get(15,TimeUnit.SECONDS));
                assertTrue(Arrays.asList(3,5).contains(db.orders.selectById(order).getStatus()));
            }
        } finally {pool.shutdownNow();assertTrue(pool.awaitTermination(10,TimeUnit.SECONDS));}
        if(nativeMySql())System.out.println("[TRADE_MYSQL_PASS] claimWinner=1 redeemRefundExclusive=true workers=4 raceOrders=4");
    }
    @Test void exhaustedAbandonedLeaseEntersReviewAndCanRepeatReviewCycle() {
        long id=BASE+11;db.paid(id);String no=apply(id).getRefundNo();db.props.setMaxAttempts(1);Long key=db.refunds.latestForOrder(id).getId();
        assertNotNull(db.refund.claim(key));db.jdbc.update("UPDATE tb_refund_record SET lease_until=TIMESTAMPADD(SECOND,-1,CURRENT_TIMESTAMP) WHERE id=?",key);
        assertNull(db.refund.claim(key));assertEquals("REVIEW",db.refund.query(id,id).getRefundStatus());
        db.refund.resume(no,99L);doThrow(new IllegalStateException("未知")).when(db.channel).refund(any());db.task.runOnce();
        assertEquals("REVIEW",db.refund.query(id,id).getRefundStatus());assertEquals(Integer.valueOf(5),db.orders.selectById(id).getStatus());
    }

    @Test void requestAndCompletionAuditFailuresRollBackAndRecover() {
        long id=BASE+12;db.paid(id);
        doThrow(new IllegalStateException("审计故障")).when(db.audits).insert(any());
        assertThrows(IllegalStateException.class,()->apply(id));assertEquals(Integer.valueOf(2),db.orders.selectById(id).getStatus());
        assertEquals(0,db.count("tb_refund_record",id));reset(db.audits);String no=apply(id).getRefundNo();
        doThrow(new IllegalStateException("成功审计故障")).when(db.audits).insert(any());
        db.task.runOnce();assertEquals(Integer.valueOf(5),db.orders.selectById(id).getStatus());assertEquals(9,db.stock(id));
        assertEquals("PENDING",db.refund.query(id,id).getRefundStatus());assertEquals(0,db.count("tb_order_outbox",id));
        reset(db.audits);db.due();db.task.runOnce();assertEquals(no,db.refund.query(id,id).getRefundNo());
        assertEquals(Integer.valueOf(6),db.orders.selectById(id).getStatus());assertEquals(10,db.stock(id));
    }

    @Test void concurrentSameRequestCreatesOneDurableRefund() throws Exception {
        long id=BASE+13;db.paid(id);ExecutorService pool=Executors.newFixedThreadPool(4);CountDownLatch start=new CountDownLatch(1);
        try {
            List<Future<String>> results=new ArrayList<>();
            for(int i=0;i<12;i++)results.add(pool.submit(()->{start.await();return apply(id).getRefundNo();}));
            start.countDown();Set<String> numbers=new HashSet<>();for(Future<String> f:results)numbers.add(f.get(15,TimeUnit.SECONDS));
            assertEquals(1,numbers.size());assertEquals(1,db.count("tb_refund_record",id));assertEquals(2,db.count("tb_business_audit",id));
            assertEquals(9,db.stock(id));conflict(()->db.refund.request(id,id,req("different")));
        } finally{pool.shutdownNow();assertTrue(pool.awaitTermination(10,TimeUnit.SECONDS));}
    }
}
