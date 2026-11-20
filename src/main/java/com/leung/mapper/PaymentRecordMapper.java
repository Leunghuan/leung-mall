package com.leung.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.leung.entity.PaymentRecord;

/** 仅基础读写映射；不在Mapper中执行支付/退款或更改订单。 */
public interface PaymentRecordMapper extends BaseMapper<PaymentRecord> {
    default PaymentRecord successfulForOrder(Long orderId) {
        return selectOne(Wrappers.<PaymentRecord>lambdaQuery().eq(PaymentRecord::getOrderId, orderId)
                .eq(PaymentRecord::getStatus, "SUCCEEDED"));
    }
    default PaymentRecord findByPayNo(String value) {
        return selectOne(Wrappers.<PaymentRecord>lambdaQuery().eq(PaymentRecord::getPayNo, value));
    }
    /** 幂等键范围是用户+本类业务；相同键命中后仍须由后续服务核对订单、金额等内容。 */
    default PaymentRecord findByRequestKey(Long userId, String requestKey) {
        return selectOne(Wrappers.<PaymentRecord>lambdaQuery().eq(PaymentRecord::getUserId, userId)
                .eq(PaymentRecord::getRequestKey, requestKey));
    }
}
