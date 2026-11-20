package com.leung.service;

import lombok.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * 纯本地模拟渠道：仅构造确定的成功回执，没有扣钱、网络调用或独立数据库副作用。
 * 因此可和本地业务放在同一事务内；将来接真实渠道不能沿用此原子性假设。
 */
@Component
@ConditionalOnProperty(name = "leung.payment.mock-enabled", havingValue = "true")
public class MockPaymentChannel {
    public Receipt pay(String payNo, Long amount) {
        // 同一个业务号得到同一个模拟渠道号；不使用每次变化的随机号假装同一笔交易。
        return new Receipt(payNo, amount, "CNY", "MOCK:" + payNo);
    }

    /** 仅在进程内传递，不提供让客户端伪造成功通知的公开HTTP入口。 */
    @Value
    public static class Receipt {
        String payNo;
        Long amount;
        String currency;
        String channelTradeNo;
    }
}
