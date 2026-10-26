package com.leung.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

/** 建单处理状态与订单的支付状态是两套状态：CREATED 仍可能是未支付订单。 */
@Data
@TableName("tb_order_reservation")
public class OrderReservation {
    public static final String PENDING = "PENDING";
    public static final String CREATED = "CREATED";
    public static final String REJECTED = "REJECTED";
    public static final String RELEASE_NONE = "NONE";
    public static final String RELEASE_PENDING = "PENDING";
    public static final String RELEASE_DONE = "DONE";

    @TableId(type = IdType.INPUT)
    private Long orderId;
    private Long userId;
    private Long voucherId;
    private Long reservedAt;
    private String state;
    private String rejectReason;
    private Long nextRepairAt;
    private String releaseStatus;
    private Long releaseRetryAt;
    private Integer releaseAttempts;
    private String lastError;
}
