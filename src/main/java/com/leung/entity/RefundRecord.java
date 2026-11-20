package com.leung.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;
import lombok.experimental.Accessors;
import java.time.LocalDateTime;

/** 退款业务流水及后续任务基础；本步没有退款处理器。 */
@Data
@Accessors(chain = true)
@TableName("tb_refund_record")
public class RefundRecord {
    /** 仅数据库行主键，业务交互使用独立业务单号/事件号。 */
    @TableId(type = IdType.AUTO)
    private Long id;
    /** 退款业务单号，后续渠道重试沿用同一号码。 */
    private String refundNo;
    /** 原支付业务单号，后续服务校验其成功状态及订单归属。 */
    private String payNo;
    /** 关联订单。 */
    private Long orderId;
    /** 申请用户。 */
    private Long userId;
    /** 店铺快照。 */
    private Long shopId;
    /** 用户范围内的退款请求幂等键。 */
    private String requestKey;
    /** 模拟渠道。 */
    private String channel;
    /** 退款金额，整数分；正数约束不等于已经验证全额退款资格。 */
    private Long amount;
    /** 币种，当前CNY。 */
    private String currency;
    /** 申请原因摘要。 */
    private String reason;
    /** RefundStatus对应字符串，默认PENDING。 */
    private String status;
    /** 渠道退款号，未返回时为NULL。 */
    private String channelRefundNo;
    /** 未来实际领取次数，默认0。 */
    private Integer attempts;
    /** 未来任务下次可重试时刻，不是核销有效期。 */
    private LocalDateTime nextRetryAt;
    /** 未来每次领取的新凭证，不是固定实例名。 */
    private String leaseOwner;
    /** 租约到期可恢复，不代表退款失败。 */
    private LocalDateTime leaseUntil;
    /** 明确失败或待核查原因代码。 */
    private String failureCode;
    /** 错误摘要，不保存认证信息。 */
    private String lastError;
    /** 确认退款成功时间，上海时间。 */
    private LocalDateTime refundedAt;
    /** 明确成功/失败时间，结果未知不填写。 */
    private LocalDateTime completedAt;
    /** 数据库创建时间。 */
    private LocalDateTime createTime;
    /** 数据库更新时间。 */
    private LocalDateTime updateTime;
    // blocking_order_id由数据库生成，不映射到可写Java属性，应用不能自行赋值。
}
