package com.leung.dto;

import lombok.Data;
import java.time.LocalDateTime;

/** 返回已持久化的支付事实；replayed只表示重读原结果，不表示再次执行支付。 */
@Data
public class PaymentResultDTO {
    private Long orderId;
    private String payNo;
    /** 支付流水字符串状态，与订单数字状态分开。 */
    private String paymentStatus;
    private Integer orderStatus;
    /** 单位分，来自流水且已经核对订单快照。 */
    private Long amount;
    private String currency;
    private String channelTradeNo;
    private LocalDateTime paidAt;
    private boolean replayed;
}
