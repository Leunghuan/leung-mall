package com.leung.dto;

import lombok.Data;
import java.time.LocalDateTime;

/** processingStatus 表示建单结果；orderStatus 沿用 1 未支付、4 已取消等既有数字。 */
@Data
public class OrderResultDTO {
    private Long orderId;
    private String processingStatus;
    private Integer orderStatus;
    private String failureReason;
    private Long reservedAt;
    private LocalDateTime createdAt;
    private String releaseStatus;
}
