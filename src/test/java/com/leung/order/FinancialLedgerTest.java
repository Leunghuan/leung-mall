package com.leung.order;

import com.leung.constant.PaymentStatus;
import com.leung.constant.RefundStatus;
import com.leung.entity.*;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;
import static org.junit.jupiter.api.Assertions.*;

/** 仅操作测试库流水，不调用渠道、不修改真实订单；验证映射、业务唯一键和事务能力。 */
class FinancialLedgerTest {
    static PaymentRecord payment(String no, long order, long user, String key) {
        return new PaymentRecord().setPayNo(no).setOrderId(order).setUserId(user).setShopId(1L)
                .setRequestKey(key).setAmount(3000000000L);
    }
    static RefundRecord refund(String no, long order, long user, String key) {
        return new RefundRecord().setRefundNo(no).setPayNo("PAY-" + order).setOrderId(order).setUserId(user)
                .setShopId(1L).setRequestKey(key).setAmount(3000000000L);
    }
    static BusinessAudit audit(String event, long order) {
        return new BusinessAudit().setEventId(event).setOrderId(order).setBizType("PAYMENT").setBizNo("PAY-" + order)
                .setAction("PAYMENT_REQUESTED").setOperatorType("SYSTEM").setResult("PENDING")
                .setFromOrderStatus(1).setToOrderStatus(1).setDetail("模拟业务摘要").setTraceId("trace-test");
    }

    @Test void mybatisMappingPreservesLongCentsDefaultsAndIndependentBusinessNumbers() throws Exception {
        FinancialLedgerDatabase db = new FinancialLedgerDatabase();
        PaymentRecord pay = payment("PAY-101", 101, 1, "request-pay");
        db.payments.insert(pay); assertNotNull(pay.getId());
        PaymentRecord stored = db.payments.findByPayNo("PAY-101");
        assertEquals(pay.getId(), stored.getId()); assertEquals(Long.valueOf(3000000000L), stored.getAmount());
        assertEquals("PENDING", stored.getStatus()); assertEquals("MOCK", stored.getChannel());
        assertEquals("CNY", stored.getCurrency()); assertNull(stored.getChannelTradeNo()); assertNotNull(stored.getCreateTime());
        assertEquals(stored.getId(), db.payments.findByRequestKey(1L,"request-pay").getId());
        RefundRecord refund = refund("REF-101",101,1,"request-refund"); db.refunds.insert(refund);
        RefundRecord returned = db.refunds.findByRefundNo("REF-101");
        assertEquals("PAY-101", returned.getPayNo()); assertEquals(Integer.valueOf(0), returned.getAttempts());
        assertEquals("PENDING", returned.getStatus()); assertNotNull(returned.getNextRetryAt());
        assertNull(returned.getLeaseOwner()); assertNull(returned.getRefundedAt());
        db.audits.insert(audit("AUDIT-101",101));
        assertEquals("trace-test", db.audits.findByEventId("AUDIT-101").getTraceId());
    }

    @Test void businessAndUserRequestAndChannelNumbersAreUnique() throws Exception {
        FinancialLedgerDatabase db = new FinancialLedgerDatabase();
        db.payments.insert(payment("PAY-A",101,1,"request").setChannelTradeNo("channel-1"));
        assertThrows(DuplicateKeyException.class, () -> db.payments.insert(payment("PAY-A",102,2,"other")));
        assertThrows(DuplicateKeyException.class, () -> db.payments.insert(payment("PAY-B",102,1,"request")));
        assertThrows(DuplicateKeyException.class, () -> db.payments.insert(payment("PAY-C",103,2,"new").setChannelTradeNo("channel-1")));
        db.payments.insert(payment("PAY-D",104,2,"request")); // 不同用户可使用相同请求键。
        db.payments.insert(payment("PAY-E",105,1,"REQUEST"));
        db.refunds.insert(refund("REF-A",101,1,"request")); // 支付与退款分属不同幂等空间。
        assertThrows(DuplicateKeyException.class, () -> db.refunds.insert(refund("REF-B",102,1,"request")));
        db.audits.insert(audit("EVENT-A",101));
        assertThrows(DuplicateKeyException.class, () -> db.audits.insert(audit("EVENT-A",102)));
    }

    @Test void generatedOrderGuardBlocksActiveUnknownAndSuccessButKeepsFailedHistory() throws Exception {
        FinancialLedgerDatabase db = new FinancialLedgerDatabase();
        PaymentRecord original = payment("PAY-OLD",101,1,"old"); db.payments.insert(original);
        assertThrows(DuplicateKeyException.class, () -> db.payments.insert(payment("PAY-NEW",101,1,"new")));
        db.payments.updateById(original.setStatus(PaymentStatus.REVIEW.name()));
        assertThrows(DuplicateKeyException.class, () -> db.payments.insert(payment("PAY-NEW",101,1,"new")));
        db.payments.updateById(original.setStatus(PaymentStatus.FAILED.name()));
        PaymentRecord next = payment("PAY-NEW",101,1,"new"); db.payments.insert(next);
        db.payments.updateById(next.setStatus(PaymentStatus.SUCCEEDED.name()));
        assertThrows(DuplicateKeyException.class, () -> db.payments.updateById(original.setStatus(PaymentStatus.SUCCEEDED.name())));
        RefundRecord first = refund("REF-OLD",101,1,"r-old"); db.refunds.insert(first);
        db.refunds.updateById(first.setStatus(RefundStatus.REVIEW.name()));
        assertThrows(DuplicateKeyException.class, () -> db.refunds.insert(refund("REF-NEW",101,1,"r-new")));
        db.refunds.updateById(first.setStatus(RefundStatus.FAILED.name()));
        RefundRecord second = refund("REF-NEW",101,1,"r-new"); db.refunds.insert(second);
        db.refunds.updateById(second.setStatus(RefundStatus.SUCCEEDED.name()));
        assertThrows(DuplicateKeyException.class, () -> db.refunds.insert(refund("REF-THIRD",101,1,"r-third")));
    }

    @Test void invalidAmountsStatesOwnersAndHalfLeaseAreRejected() throws Exception {
        FinancialLedgerDatabase db = new FinancialLedgerDatabase();
        assertThrows(DataIntegrityViolationException.class, () -> db.payments.insert(payment("P0",101,1,"p0").setAmount(0L)));
        assertThrows(DataIntegrityViolationException.class, () -> db.payments.insert(payment("PN",101,1,"pn").setStatus("BOGUS")));
        assertThrows(DataIntegrityViolationException.class, () -> db.refunds.insert(refund("RN",101,1,"rn").setAmount(-1L)));
        assertThrows(DataIntegrityViolationException.class, () -> db.refunds.insert(refund("RA",101,1,"ra").setAttempts(-1)));
        assertThrows(DataIntegrityViolationException.class, () -> db.refunds.insert(refund("RL",101,1,"rl").setLeaseOwner("half-lease")));
        assertThrows(DataIntegrityViolationException.class, () -> db.audits.insert(audit("A0",101).setOperatorType("USER")));
        assertThrows(DataIntegrityViolationException.class, () -> db.audits.insert(audit("A1",101).setOperatorId(1L)));
    }

    @Test void ledgerAndAuditCanCommitOrRollBackAsOneTransaction() throws Exception {
        FinancialLedgerDatabase db = new FinancialLedgerDatabase(); db.audits.insert(audit("EXISTING",101));
        assertThrows(DuplicateKeyException.class, () -> db.transaction.execute(status -> {
            db.payments.insert(payment("P-TX",102,1,"tx-pay")); db.refunds.insert(refund("R-TX",102,1,"tx-refund"));
            db.audits.insert(audit("EXISTING",102)); return null;
        }));
        assertNull(db.payments.findByPayNo("P-TX")); assertNull(db.refunds.findByRefundNo("R-TX"));
        assertEquals(Long.valueOf(101), db.audits.findByEventId("EXISTING").getOrderId());
        db.transaction.execute(status -> {
            db.payments.insert(payment("P-TX",102,1,"tx-pay")); db.refunds.insert(refund("R-TX",102,1,"tx-refund"));
            db.audits.insert(audit("NEW",102)); return null;
        });
        assertNotNull(db.payments.findByPayNo("P-TX")); assertNotNull(db.refunds.findByRefundNo("R-TX"));
    }

    @Test void terminalStatusesCannotRestartAndReviewDoesNotPretendToBeFailure() {
        for (PaymentStatus state : new PaymentStatus[]{PaymentStatus.SUCCEEDED, PaymentStatus.FAILED, PaymentStatus.CLOSED})
            for (PaymentStatus to : PaymentStatus.values()) assertFalse(state.canTransitionTo(to));
        for (RefundStatus state : new RefundStatus[]{RefundStatus.SUCCEEDED, RefundStatus.FAILED})
            for (RefundStatus to : RefundStatus.values()) assertFalse(state.canTransitionTo(to));
        assertTrue(PaymentStatus.PENDING.canTransitionTo(PaymentStatus.REVIEW));
        assertTrue(RefundStatus.PROCESSING.canTransitionTo(RefundStatus.REVIEW));
        assertFalse(RefundStatus.REVIEW.canTransitionTo(RefundStatus.PROCESSING));
        assertThrows(IllegalStateException.class, () -> RefundStatus.SUCCEEDED.requireTransitionTo(RefundStatus.PENDING));
    }
}
