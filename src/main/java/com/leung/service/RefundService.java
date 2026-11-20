package com.leung.service;

import cn.hutool.json.JSONUtil;
import com.leung.config.RefundProperties;
import com.leung.constant.OrderStatus;
import com.leung.constant.RefundStatus;
import com.leung.dto.*;
import com.leung.dto.mq.RedisStockReleaseMessage;
import com.leung.entity.*;
import com.leung.mapper.*;
import com.leung.utils.TraceId;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import java.time.LocalDateTime;
import java.util.*;

/**
 * 申请/领取/完成分别提交短事务，渠道在事务外执行。始终先锁订单、再锁退款，避免锁顺序反转。
 * 请求幂等、渠道幂等、数据库库存和Redis归还任务各有独立保障，不能以任务重试代替业务幂等。
 */
@Service
@ConditionalOnProperty(name="leung.payment.mock-enabled",havingValue="true")
@RequiredArgsConstructor
public class RefundService {
    private final VoucherOrderMapper orders;
    private final PaymentRecordMapper payments;
    private final RefundRecordMapper refunds;
    private final BusinessAuditMapper audits;
    private final OrderOutboxMapper outbox;
    private final SeckillVoucherMapper stocks;
    private final RefundProperties properties;
    private final TransactionTemplate transaction;

    public RefundResultDTO request(Long user,Long orderId,RefundRequest request) {
        if(user==null || user<=0) throw error(HttpStatus.UNAUTHORIZED,"请先登录");
        if(orderId==null || orderId<=0 || request==null || request.getRequestKey()==null
                || !request.getRequestKey().matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,63}")
                || request.getReason()!=null && request.getReason().length()>255)
            throw error(HttpStatus.BAD_REQUEST,"退款请求键、订单号或原因无效");
        String reason=request.getReason()==null || request.getReason().trim().isEmpty()?null:request.getReason().trim();
        try {
            return transaction.execute(tx->{
                VoucherOrder order=owned(orders.lockForUpdate(orderId),user);
                RefundRecord previous=refunds.findByRequestKey(user,request.getRequestKey());
                if(previous!=null) {
                    if(!orderId.equals(previous.getOrderId()) || !Objects.equals(reason,previous.getReason()))
                        throw error(HttpStatus.CONFLICT,"同一退款请求键不能更换订单或原因");
                    return result(order,previous);
                }
                if(!Integer.valueOf(OrderStatus.Codes.PAID).equals(order.getStatus()))
                    throw error(HttpStatus.CONFLICT,"仅已支付且未核销的订单可以申请退款，重复申请请沿用原键");
                PaymentRecord paid=paid(order);
                OrderStatus.PAID.requireTransitionTo(OrderStatus.REFUNDING);
                if(orders.startRefund(orderId)!=1) throw error(HttpStatus.CONFLICT,"订单状态已变化");
                LocalDateTime now=orders.databaseNow();
                RefundRecord row=new RefundRecord().setRefundNo("REF-"+UUID.randomUUID().toString().replace("-",""))
                        .setPayNo(paid.getPayNo()).setOrderId(orderId).setUserId(user).setShopId(order.getShopId())
                        .setRequestKey(request.getRequestKey()).setChannel("MOCK").setCurrency("CNY")
                        .setAmount(paid.getAmount()).setReason(reason).setStatus(RefundStatus.PENDING.name())
                        .setAttempts(0).setNextRetryAt(now).setCreateTime(now).setUpdateTime(now);
                if(refunds.insert(row)!=1) throw new IllegalStateException("退款申请写入失败");
                audit(order,row,"REFUND_REQUESTED","USER",user,OrderStatus.Codes.PAID,OrderStatus.Codes.REFUNDING,now,false);
                return result(orders.selectById(orderId),row);
            });
        } catch(DuplicateKeyException duplicate) { throw error(HttpStatus.CONFLICT,"请求键或订单已有退款流水，请沿用原键查询"); }
    }

    /** 查询与申请都只返回本人数据；多次查询不执行渠道，也不修改重试时间。 */
    public RefundResultDTO query(Long user,Long orderId) {
        return transaction.execute(tx->{
            VoucherOrder order=owned(orders.selectById(orderId),user);
            RefundRecord row=refunds.latestForOrder(orderId);
            if(row==null) throw error(HttpStatus.NOT_FOUND,"退款申请不存在");
            return result(order,row);
        });
    }

    public List<Long> candidates() { return refunds.candidates(properties.getBatchSize()); }

    public RefundRecord claim(Long id) {
        RefundRecord hint=refunds.selectById(id);
        if(hint==null) return null;
        return transaction.execute(tx->{
            VoucherOrder order=orders.lockForUpdate(hint.getOrderId());
            RefundRecord row=refunds.lock(id);
            LocalDateTime now=orders.databaseNow();
            if(row==null || order==null || !Integer.valueOf(OrderStatus.Codes.REFUNDING).equals(order.getStatus())) return null;
            boolean eligible="PENDING".equals(row.getStatus()) && !row.getNextRetryAt().isAfter(now)
                    || "PROCESSING".equals(row.getStatus()) && row.getLeaseUntil()!=null && !row.getLeaseUntil().isAfter(now);
            if(!eligible) return null;
            if(row.getAttempts()>=properties.getMaxAttempts()) {
                refunds.reschedule(id,"REVIEW",0,"领取次数耗尽，结果待核查");
                audit(order,row,"REFUND_REVIEW","SYSTEM",null,5,5,now,true);
                return null;
            }
            String owner=UUID.randomUUID().toString();
            if(refunds.claim(id,owner,properties.getLeaseSeconds(),properties.getMaxAttempts())!=1) return null;
            return refunds.selectById(id);
        });
    }

    /** 外部副作用发生后的完成空窗：只有有效租约才能提交，失效返回false供新领取者恢复。 */
    public boolean complete(RefundRecord claimed,MockRefundChannel.Receipt receipt) {
        return Boolean.TRUE.equals(transaction.execute(tx->{
            VoucherOrder order=orders.lockForUpdate(claimed.getOrderId());
            RefundRecord row=refunds.lock(claimed.getId());
            LocalDateTime now=orders.databaseNow();
            if(!owns(row,claimed,now)) return false;
            if(order==null || !Integer.valueOf(OrderStatus.Codes.REFUNDING).equals(order.getStatus()))
                throw new IllegalStateException("退款中的订单状态不一致");
            PaymentRecord original=paid(order);
            if(!original.getPayNo().equals(row.getPayNo()) || !original.getAmount().equals(row.getAmount())
                    || !order.getUserId().equals(row.getUserId()) || !order.getShopId().equals(row.getShopId())
                    || !"MOCK".equals(row.getChannel()) || !"CNY".equals(row.getCurrency()) || receipt==null
                    || !row.getRefundNo().equals(receipt.getRefundNo()) || !row.getPayNo().equals(receipt.getPayNo())
                    || !row.getAmount().equals(receipt.getAmount()) || !"CNY".equals(receipt.getCurrency())
                    || receipt.isAccepted() && !("MOCK:"+row.getRefundNo()).equals(receipt.getChannelRefundNo()))
                throw new IllegalArgumentException("退款回执或全额退款凭据不一致");
            String state=receipt.isAccepted()?"SUCCEEDED":"FAILED";
            RefundStatus.PROCESSING.requireTransitionTo(RefundStatus.valueOf(state));
            // 该SQL再次检查租约当前仍有效；失败时不能改订单、返库存或追加成功审计。
            if(refunds.complete(row.getId(),claimed.getLeaseOwner(),state,
                    receipt.isAccepted()?receipt.getChannelRefundNo():null,receipt.isAccepted()?null:"CHANNEL_REJECTED")!=1) return false;
            if(receipt.isAccepted()) {
                OrderStatus.REFUNDING.requireTransitionTo(OrderStatus.REFUNDED);
                if(orders.finishRefund(order.getId())!=1) throw new IllegalStateException("退款订单更新失败");
                if(stocks.update(null,com.baomidou.mybatisplus.core.toolkit.Wrappers.<SeckillVoucher>lambdaUpdate()
                        .setSql("stock=stock+1").eq(SeckillVoucher::getVoucherId,order.getVoucherId()))!=1)
                    throw new IllegalStateException("退款关联库存记录缺失");
                VoucherOrder done=orders.selectById(order.getId());
                String eventId=OrderOutbox.REDIS_STOCK_RELEASE+":"+order.getId();
                RedisStockReleaseMessage message=new RedisStockReleaseMessage(eventId,String.valueOf(order.getId()),
                        String.valueOf(order.getUserId()),String.valueOf(order.getVoucherId()));
                OrderOutbox event=new OrderOutbox(); event.setEventId(eventId); event.setEventType(OrderOutbox.REDIS_STOCK_RELEASE);
                event.setOrderId(order.getId()); event.setPayload(JSONUtil.toJsonStr(message)); event.setStatus(OrderOutbox.PENDING);
                event.setAttempts(0); event.setNextRetryAt(done.getRefundTime()); event.setCreateTime(done.getRefundTime()); event.setUpdateTime(done.getRefundTime());
                if(outbox.insert(event)!=1) throw new IllegalStateException("退款库存归还任务写入失败");
                audit(order,row,"REFUND_SUCCEEDED","SYSTEM",null,5,6,done.getRefundTime(),false);
            } else {
                // 只有明确不会退款的拒绝才恢复PAID；保留失败流水，允许用户新key重试。
                OrderStatus.REFUNDING.requireTransitionTo(OrderStatus.PAID);
                if(orders.rejectRefund(order.getId())!=1) throw new IllegalStateException("退款失败订单恢复失败");
                audit(order,row,"REFUND_FAILED","SYSTEM",null,5,2,now,false);
            }
            return true;
        }));
    }

    public boolean retry(RefundRecord claimed,Exception failure) {
        return Boolean.TRUE.equals(transaction.execute(tx->{
            VoucherOrder order=orders.lockForUpdate(claimed.getOrderId());
            RefundRecord row=refunds.lock(claimed.getId()); LocalDateTime now=orders.databaseNow();
            if(!owns(row,claimed,now)) return false;
            String state=row.getAttempts()>=properties.getMaxAttempts()?"REVIEW":"PENDING";
            int delay=(int)Math.min(properties.getRetryMaxSeconds(),properties.getRetryInitialSeconds()*(1L<<Math.min(20,row.getAttempts()-1)));
            if(refunds.retryOwned(row.getId(),claimed.getLeaseOwner(),state,delay,failure.getClass().getSimpleName())!=1) return false;
            // 结果未知保持订单5，不释放blocking_order_id，也不返任何库存。
            if("REVIEW".equals(state)) audit(order,row,"REFUND_REVIEW","SYSTEM",null,5,5,now,true);
            return true;
        }));
    }

    /** 仅本地无资金副作用渠道允许管理员同号恢复；真实渠道必须另行确认渠道事实。 */
    public RefundResultDTO resume(String refundNo,Long adminId) {
        RefundRecord hint=refunds.findByRefundNo(refundNo);
        if(hint==null) throw error(HttpStatus.NOT_FOUND,"退款申请不存在");
        return transaction.execute(tx->{
            VoucherOrder order=orders.lockForUpdate(hint.getOrderId()); RefundRecord row=refunds.lock(hint.getId());
            if("REVIEW".equals(row.getStatus())) {
                paid(order);
                if(!"MOCK".equals(row.getChannel()) || !Integer.valueOf(5).equals(order.getStatus()))
                    throw error(HttpStatus.CONFLICT,"退款不满足本地模拟恢复条件");
                if(refunds.resume(row.getId())!=1) throw error(HttpStatus.CONFLICT,"退款状态已变化");
                audit(order,row,"REFUND_RESUMED","ADMIN",adminId,5,5,orders.databaseNow(),true);
            }
            return result(order,refunds.selectById(row.getId()));
        });
    }

    private boolean owns(RefundRecord row,RefundRecord claimed,LocalDateTime now) {
        return row!=null && "PROCESSING".equals(row.getStatus()) && Objects.equals(row.getLeaseOwner(),claimed.getLeaseOwner())
                && row.getLeaseOwner()!=null && row.getLeaseUntil()!=null && row.getLeaseUntil().isAfter(now);
    }
    private PaymentRecord paid(VoucherOrder order) {
        PaymentRecord paid=order==null?null:payments.successfulForOrder(order.getId());
        if(order==null || !order.hasCompleteSnapshot() || paid==null || !order.getPayAmount().equals(paid.getAmount())
                || !order.getUserId().equals(paid.getUserId()) || !order.getShopId().equals(paid.getShopId())
                || !"MOCK".equals(paid.getChannel()) || !"CNY".equals(paid.getCurrency()))
            throw error(HttpStatus.CONFLICT,"订单缺少完整的成功模拟支付凭据");
        return paid;
    }
    private VoucherOrder owned(VoucherOrder order,Long user) {
        if(order==null || !Objects.equals(order.getUserId(),user)) throw error(HttpStatus.NOT_FOUND,"订单不存在");
        return order;
    }
    private void audit(VoucherOrder order,RefundRecord row,String action,String actor,Long user,int from,int to,LocalDateTime now,boolean repeatable) {
        String event=action+":"+row.getRefundNo()+(repeatable?":"+UUID.randomUUID().toString().substring(0,8):"");
        if(audits.insert(new BusinessAudit().setEventId(event).setOrderId(order.getId()).setBizType("REFUND").setBizNo(row.getRefundNo())
                .setAction(action).setOperatorType(actor).setOperatorId(user).setFromOrderStatus(from).setToOrderStatus(to)
                .setResult("REFUND_FAILED".equals(action)?"FAILURE":"REFUND_SUCCEEDED".equals(action)?"SUCCESS":"PENDING")
                .setTraceId(TraceId.current()).setCreateTime(now))!=1) throw new IllegalStateException("退款审计写入失败");
    }
    private RefundResultDTO result(VoucherOrder order,RefundRecord row) {
        RefundResultDTO dto=new RefundResultDTO(); dto.setOrderId(order.getId()); dto.setOrderStatus(order.getStatus());
        dto.setRefundNo(row.getRefundNo()); dto.setPayNo(row.getPayNo()); dto.setAmount(row.getAmount()); dto.setCurrency(row.getCurrency());
        dto.setRefundStatus(row.getStatus()); dto.setRefundedAt(row.getRefundedAt()); dto.setAttempts(row.getAttempts()); dto.setFailureCode(row.getFailureCode());
        return dto;
    }
    private ResponseStatusException error(HttpStatus code,String message) { return new ResponseStatusException(code,message); }
}
