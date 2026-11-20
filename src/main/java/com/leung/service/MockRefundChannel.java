package com.leung.service;
import com.leung.entity.RefundRecord;
import lombok.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/** 无真实资金/独立写库副作用，同一个refundNo始终对应同一个渠道号；异常场景由测试替身注入。 */
@Component
@ConditionalOnProperty(name="leung.payment.mock-enabled",havingValue="true")
public class MockRefundChannel {
    public Receipt refund(RefundRecord record) {
        return new Receipt(record.getRefundNo(),record.getPayNo(),record.getAmount(),"CNY",true,"MOCK:"+record.getRefundNo());
    }
    @Value public static class Receipt {
        String refundNo;
        String payNo;
        Long amount;
        String currency;
        /** false只能表示明确拒绝且不会退款，网络超时应抛异常并保持未知。 */
        boolean accepted;
        String channelRefundNo;
    }
}
