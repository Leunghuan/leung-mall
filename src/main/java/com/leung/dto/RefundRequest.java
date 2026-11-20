package com.leung.dto;
import lombok.Data;

/** 金额不接收客户端参数，退款只能取原成功支付的全额。 */
@Data
public class RefundRequest {
    private String requestKey;
    private String reason;
}
