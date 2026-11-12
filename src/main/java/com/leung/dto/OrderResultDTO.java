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
    /** 订单创建后返回固定付款截止时间；尚未建单时为空，查询不会续期。 */
    private LocalDateTime expireAt;
    private String releaseStatus;
}
