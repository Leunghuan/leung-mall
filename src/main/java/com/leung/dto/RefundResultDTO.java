package com.leung.dto;
import lombok.Data;
import java.time.LocalDateTime;

/** 不向用户暴露租约凭证或内部异常，只返回自己的业务状态。 */
@Data
public class RefundResultDTO {
    private Long orderId;
    private String refundNo;
    private String payNo;
    private String refundStatus;
    private Integer orderStatus;
    private Long amount;
    private String currency;
    private Integer attempts;
    private LocalDateTime refundedAt;
    private String failureCode;
}
