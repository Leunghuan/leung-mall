package com.leung.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;
import lombok.experimental.Accessors;
import java.time.LocalDateTime;

/** 交易业务审计，与AuthAudit权限审计分开；后续业务动作同事务追加。 */
@Data
@Accessors(chain = true)
@TableName("tb_business_audit")
public class BusinessAudit {
    /** 仅数据库行主键，业务交互使用独立业务单号/事件号。 */
    @TableId(type = IdType.AUTO)
    private Long id;
    /** 审计逻辑事件号，唯一；同一通知重试不应新增第二条。 */
    private String eventId;
    /** 关联订单。 */
    private Long orderId;
    /** ORDER/PAYMENT/REFUND/REDEEM。 */
    private String bizType;
    /** 支付号、退款号或其他业务标识，不是本表id。 */
    private String bizNo;
    /** 后续服务固定填写的动作，如PAYMENT_SUCCEEDED。 */
    private String action;
    /** USER/MERCHANT/ADMIN/SYSTEM。 */
    private String operatorType;
    /** 操作人ID，系统动作留NULL。 */
    private Long operatorId;
    /** 操作结果SUCCESS/FAILURE/PENDING。 */
    private String result;
    /** 操作前订单数字状态，不是流水字符串状态。 */
    private Integer fromOrderStatus;
    /** 操作后订单数字状态。 */
    private Integer toOrderStatus;
    /** 最小必要摘要，不能保存token、密码、完整银行卡或原始请求。 */
    private String detail;
    /** 关联日志，不用于业务幂等。 */
    private String traceId;
    /** 审计创建时间，不提供自动更新字段。 */
    private LocalDateTime createTime;
}
