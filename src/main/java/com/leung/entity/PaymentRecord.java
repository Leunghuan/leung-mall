package com.leung.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;
import lombok.experimental.Accessors;
import java.time.LocalDateTime;

/** 支付业务流水；尚未接入支付服务，金额为Long整数分。 */
@Data
@Accessors(chain = true)
@TableName("tb_payment_record")
public class PaymentRecord {
    /** 仅数据库行主键，业务交互使用独立业务单号/事件号。 */
    @TableId(type = IdType.AUTO)
    private Long id;
    /** 支付业务单号，和数据库id分开，同一次业务重试不换号。 */
    private String payNo;
    /** 关联订单，不能用流水状态替代订单状态判断。 */
    private Long orderId;
    /** 支付用户，后续由登录身份与订单归属确定。 */
    private Long userId;
    /** 订单店铺快照。 */
    private Long shopId;
    /** 用户范围内的请求幂等键，不是traceId。 */
    private String requestKey;
    /** 渠道，默认MOCK。 */
    private String channel;
    /** 支付金额，单位分，后续必须核对订单快照。 */
    private Long amount;
    /** 币种，当前CNY。 */
    private String currency;
    /** PaymentStatus对应字符串；SQL默认PENDING。 */
    private String status;
    /** 渠道交易号，未知时保持NULL，不能用空串占唯一键。 */
    private String channelTradeNo;
    /** 明确失败原因代码。 */
    private String failureCode;
    /** 错误摘要，不能写token、密码或原始敏感请求。 */
    private String lastError;
    /** 确认成功时间，上海时间。 */
    private LocalDateTime paidAt;
    /** 明确终态时间，结果未知时不填。 */
    private LocalDateTime completedAt;
    /** 数据库创建时间。 */
    private LocalDateTime createTime;
    /** 数据库更新时间。 */
    private LocalDateTime updateTime;
    // blocking_order_id由数据库生成，不映射到可写Java属性，应用不能自行赋值。
}
