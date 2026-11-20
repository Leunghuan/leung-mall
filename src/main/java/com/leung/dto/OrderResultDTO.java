package com.leung.dto;

import lombok.Data;
import java.time.LocalDateTime;

/** processingStatus 表示建单结果；orderStatus 沿用 1 未支付、4 已取消等既有数字。 */
@Data
public class OrderResultDTO {
    private Long orderId;
    private String processingStatus;
    private Integer orderStatus;
    /** 数字状态保持兼容，补充枚举名称，避免前端各自解释数字。 */
    private String orderStatusName;
    /** 老订单或尚未建单时false；不能用实时券信息补成true。 */
    private boolean snapshotComplete;
    private Integer snapshotVersion;
    private Long payAmount;
    private Long voucherValue;
    private Long shopId;
    private String shopName;
    private String voucherTitle;
    private LocalDateTime useBeginTime;
    private LocalDateTime useEndTime;
    private String failureReason;
    private Long reservedAt;
    private LocalDateTime createdAt;
    /** 首次支付成功的数据库时间，重复支付请求不会刷新。 */
    private LocalDateTime payTime;
    /** 订单创建后返回固定付款截止时间；尚未建单时为空，查询不会续期。 */
    private LocalDateTime expireAt;
    private String releaseStatus;
}
