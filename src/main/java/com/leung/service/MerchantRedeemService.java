package com.leung.service;

import com.leung.auth.AccessService;
import com.leung.constant.OrderStatus;
import com.leung.entity.BusinessAudit;
import com.leung.entity.PaymentRecord;
import com.leung.entity.VoucherOrder;
import com.leung.mapper.*;
import com.leung.utils.TraceId;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

/** 核销与退款均先锁订单；商家归属以订单店铺快照为准，而非当前券所属店铺。 */
@Service
@RequiredArgsConstructor
public class MerchantRedeemService {
    private final VoucherOrderMapper orders;
    private final PaymentRecordMapper payments;
    private final BusinessAuditMapper audits;
    private final AccessService access;

    @Transactional(rollbackFor=Exception.class)
    public VoucherOrder redeem(Long id) {
        if(id==null || id<=0) throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"订单号无效");
        VoucherOrder order=orders.lockForUpdate(id);
        if(order==null) throw new ResponseStatusException(HttpStatus.NOT_FOUND,"订单不存在");
        access.requireShop(order.getShopId(),"voucher:redeem");
        if(Integer.valueOf(OrderStatus.Codes.REDEEMED).equals(order.getStatus())) return order;
        PaymentRecord paid=payments.successfulForOrder(id);
        if(!order.hasCompleteSnapshot() || paid==null || !order.getPayAmount().equals(paid.getAmount())
                || !order.getUserId().equals(paid.getUserId()) || !order.getShopId().equals(paid.getShopId()))
            throw new ResponseStatusException(HttpStatus.CONFLICT,"订单快照或成功支付凭证不完整");
        if(!Integer.valueOf(OrderStatus.Codes.PAID).equals(order.getStatus()))
            throw new ResponseStatusException(HttpStatus.CONFLICT,"仅已支付且未退款的订单可以核销");
        OrderStatus.PAID.requireTransitionTo(OrderStatus.REDEEMED);
        if(orders.redeemPaid(id)!=1) throw new ResponseStatusException(HttpStatus.CONFLICT,"订单未到核销时间或已过有效期");
        VoucherOrder used=orders.selectById(id);
        if(audits.insert(new BusinessAudit().setEventId("REDEEM:"+id).setOrderId(id).setBizType("REDEEM").setBizNo(String.valueOf(id))
                .setAction("ORDER_REDEEMED").setOperatorType(access.isAdmin()?"ADMIN":"MERCHANT").setOperatorId(access.userId())
                .setResult("SUCCESS").setFromOrderStatus(OrderStatus.Codes.PAID).setToOrderStatus(OrderStatus.Codes.REDEEMED)
                .setTraceId(TraceId.current()).setCreateTime(used.getUseTime()))!=1) throw new IllegalStateException("核销审计写入失败");
        return used;
    }
}
