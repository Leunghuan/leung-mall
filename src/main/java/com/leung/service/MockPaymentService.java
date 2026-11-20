package com.leung.service;

import com.leung.constant.OrderStatus;
import com.leung.constant.PaymentStatus;
import com.leung.dto.MockPaymentRequest;
import com.leung.dto.PaymentResultDTO;
import com.leung.entity.BusinessAudit;
import com.leung.entity.PaymentRecord;
import com.leung.entity.VoucherOrder;
import com.leung.mapper.BusinessAuditMapper;
import com.leung.mapper.PaymentRecordMapper;
import com.leung.mapper.VoucherOrderMapper;
import com.leung.utils.TraceId;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import java.time.LocalDateTime;
import java.util.Objects;
import java.util.UUID;

/** 本地模拟支付事务：订单、流水、成功审计要么一起提交，要么一起回滚，不操作库存或MQ。 */
@Service
@ConditionalOnProperty(name = "leung.payment.mock-enabled", havingValue = "true")
@RequiredArgsConstructor
public class MockPaymentService {
    private final VoucherOrderMapper orders;
    private final PaymentRecordMapper payments;
    private final BusinessAuditMapper audits;
    private final MockPaymentChannel channel;
    private final TransactionTemplate transaction;

    public PaymentResultDTO pay(Long userId, MockPaymentRequest request) {
        if (userId == null || userId <= 0) throw reject(HttpStatus.UNAUTHORIZED, "请先登录");
        if (request == null || request.getOrderId() == null || request.getOrderId() <= 0
                || request.getRequestKey() == null || !request.getRequestKey().matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,63}")) {
            throw reject(HttpStatus.BAD_REQUEST, "订单号或请求幂等键不合法");
        }
        try {
            // 显式事务便于在事务完全回滚后转换唯一键冲突；不能在事务内吞异常再继续提交。
            return transaction.execute(status -> payInTransaction(userId, request));
        } catch (DuplicateKeyException duplicate) {
            // 同订单请求已被行锁串行化；这里也兜住不同订单同时抢占同一用户请求键的竞争。
            // 不自动换key/payNo重试，否则会把一次请求变成另一笔业务。
            throw reject(HttpStatus.CONFLICT, "请求键或订单已有支付流水，请使用原请求键重试或核查");
        }
    }

    private PaymentResultDTO payInTransaction(Long userId, MockPaymentRequest request) {
        VoucherOrder order = orders.lockForUpdate(request.getOrderId());
        // 同其他本人订单接口一样，其他人的订单与不存在统一404，不泄漏订单详情。
        if (order == null || !Objects.equals(order.getUserId(), userId)) throw reject(HttpStatus.NOT_FOUND, "订单不存在");
        PaymentRecord previous = payments.findByRequestKey(userId, request.getRequestKey());
        if (previous != null) return replay(order, previous);
        if (!Integer.valueOf(OrderStatus.Codes.UNPAID).equals(order.getStatus())) {
            throw reject(HttpStatus.CONFLICT, "订单不是未支付状态，已支付请求请沿用原请求键");
        }
        if (!order.hasCompleteSnapshot() || order.getExpireAt() == null) {
            throw reject(HttpStatus.CONFLICT, "订单缺少完整成交快照或支付截止时间，不能支付");
        }
        LocalDateTime now = orders.databaseNow();
        if (!order.getExpireAt().isAfter(now) || !order.getUseEndTime().isAfter(now)) {
            throw reject(HttpStatus.CONFLICT, "支付期限或券核销有效期已结束");
        }

        PaymentRecord record = new PaymentRecord().setPayNo("PAY-" + UUID.randomUUID().toString().replace("-", ""))
                .setOrderId(order.getId()).setUserId(userId).setShopId(order.getShopId())
                .setRequestKey(request.getRequestKey()).setChannel("MOCK").setCurrency("CNY")
                .setAmount(order.getPayAmount()).setStatus(PaymentStatus.PENDING.name())
                .setCreateTime(now).setUpdateTime(now);
        // 先通过请求键/订单占位约束，才执行本地渠道；遗留PENDING/REVIEW不会被新请求绕过。
        payments.insert(record);
        confirmSuccess(order, record, channel.pay(record.getPayNo(), record.getAmount()));
        return result(orders.selectById(order.getId()), payments.selectById(record.getId()), false);
    }

    /** 本次模拟的成功处理在同一事务内调用，不是开放给客户端的回调。 */
    private void confirmSuccess(VoucherOrder order, PaymentRecord record, MockPaymentChannel.Receipt receipt) {
        if (receipt == null || !record.getPayNo().equals(receipt.getPayNo())
                || !record.getAmount().equals(receipt.getAmount()) || !"CNY".equals(receipt.getCurrency())
                || !("MOCK:" + record.getPayNo()).equals(receipt.getChannelTradeNo())) {
            throw new IllegalStateException("模拟渠道回执与支付流水不匹配，事务已终止");
        }
        OrderStatus.UNPAID.requireTransitionTo(OrderStatus.PAID);
        PaymentStatus.PENDING.requireTransitionTo(PaymentStatus.SUCCEEDED);
        // 获取行锁/构造回执期间可能跨过截止点，不能只依赖上面的Java预检。
        // 影响行数为0必须回滚刚插入的PENDING流水；不能返回支付成功。
        if (orders.payUnexpired(order.getId(), record.getAmount(), record.getShopId()) != 1) {
            throw reject(HttpStatus.CONFLICT, "订单已到期或不再满足支付条件");
        }
        LocalDateTime paidAt = orders.selectById(order.getId()).getPayTime();
        record.setStatus(PaymentStatus.SUCCEEDED.name()).setChannelTradeNo(receipt.getChannelTradeNo())
                .setPaidAt(paidAt).setCompletedAt(paidAt).setUpdateTime(paidAt);
        if (payments.updateById(record) != 1) throw new IllegalStateException("支付流水更新失败");
        BusinessAudit audit = new BusinessAudit().setEventId("PAYMENT_SUCCEEDED:" + record.getPayNo())
                .setOrderId(order.getId()).setBizType("PAYMENT").setBizNo(record.getPayNo())
                .setAction("PAYMENT_SUCCEEDED").setOperatorType("USER").setOperatorId(order.getUserId())
                .setResult("SUCCESS").setFromOrderStatus(OrderStatus.Codes.UNPAID).setToOrderStatus(OrderStatus.Codes.PAID)
                .setDetail("本地模拟支付成功，金额" + record.getAmount() + "分")
                .setTraceId(TraceId.current()).setCreateTime(paidAt);
        // 审计插入失败必须抛出异常，订单和流水跟着回滚；不要异步补一条虚假的成功事实。
        if (audits.insert(audit) != 1) throw new IllegalStateException("支付成功审计写入失败");
    }

    private PaymentResultDTO replay(VoucherOrder order, PaymentRecord record) {
        if (!Objects.equals(order.getId(), record.getOrderId()) || !Objects.equals(order.getPayAmount(), record.getAmount())
                || !Objects.equals(order.getShopId(), record.getShopId())
                || !"MOCK".equals(record.getChannel()) || !"CNY".equals(record.getCurrency())) {
            throw reject(HttpStatus.CONFLICT, "同一请求键不能更换订单或支付内容");
        }
        PaymentStatus state = PaymentStatus.valueOf(record.getStatus());
        if (state == PaymentStatus.PENDING || state == PaymentStatus.REVIEW) {
            throw reject(HttpStatus.CONFLICT, "支付流水仍在处理或待核查，未再次执行支付");
        }
        OrderStatus orderState = OrderStatus.fromCode(order.getStatus());
        if (state == PaymentStatus.SUCCEEDED && ((orderState != OrderStatus.PAID && orderState != OrderStatus.REDEEMED
                && orderState != OrderStatus.REFUNDING && orderState != OrderStatus.REFUNDED)
                || record.getPaidAt() == null)) throw new IllegalStateException("成功支付流水与订单状态不一致");
        // 已成功后再次请求，即使现在已超过支付期限，也重读原事实；不再扣款/记审计/改时间。
        // 明确失败/关闭的原请求也只返回原终态；若要新尝试，须新key且订单仍允许支付。
        return result(order, record, true);
    }

    private PaymentResultDTO result(VoucherOrder order, PaymentRecord record, boolean replayed) {
        PaymentResultDTO result = new PaymentResultDTO();
        result.setOrderId(order.getId()); result.setPayNo(record.getPayNo()); result.setPaymentStatus(record.getStatus());
        result.setOrderStatus(order.getStatus()); result.setAmount(record.getAmount()); result.setCurrency(record.getCurrency());
        result.setChannelTradeNo(record.getChannelTradeNo()); result.setPaidAt(record.getPaidAt()); result.setReplayed(replayed);
        return result;
    }

    private ResponseStatusException reject(HttpStatus status, String message) { return new ResponseStatusException(status, message); }
}
