package com.leung.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 订单本地事件待办：到期检查事件已经与新订单一起提交，后续处理器在事务外执行网络操作。
 * 到期事件支持租约领取和发送，投递开关默认关闭；SUCCEEDED也不表示订单已关单。
 * 时间统一使用上海时间；所有状态常量只描述任务，不是订单支付状态。
 */
@Data
@TableName("tb_order_outbox")
public class OrderOutbox {
    public static final String ORDER_TIMEOUT_CHECK = "ORDER_TIMEOUT_CHECK";
    public static final String REDIS_STOCK_RELEASE = "REDIS_STOCK_RELEASE";
    public static final String PENDING = "PENDING";
    public static final String PROCESSING = "PROCESSING";
    public static final String SUCCEEDED = "SUCCEEDED";
    public static final String FAILED = "FAILED";

    /** 数据库任务主键；不代替跨重试保持不变的 eventId。 */
    @TableId(type = IdType.AUTO)
    private Long id;
    /** 稳定事件号，数据库唯一约束防止重复登记同一事件。 */
    private String eventId;
    /** 决定后续处理器执行发送定时消息还是归还 Redis 库存。 */
    private String eventType;
    private Long orderId;
    /** 到期检查为OrderTimeoutCheckMessage；已建订单取消的库存归还为RedisStockReleaseMessage。 */
    private String payload;
    /** 定时消息的目标时刻，必须沿用订单 expireAt；其他任务可为空。 */
    private LocalDateTime deliverAt;
    private String status;
    private Integer attempts;
    /** 下次允许尝试的时间；可以立刻发消息给 RocketMQ，让服务端等到 deliverAt。 */
    private LocalDateTime nextRetryAt;
    /** 后续每次领取生成新凭证，防止租约过期的旧工作线程覆盖新处理结果。 */
    private String leaseOwner;
    private LocalDateTime leaseUntil;
    private String lastError;
    /** 任务完成时间；定时消息发送成功，不等于订单已经被取消。 */
    private LocalDateTime completedAt;
    /** 时间、初始状态和次数可由数据库默认值填充，使用后需要重新查询获取。 */
    private LocalDateTime createTime;
    private LocalDateTime updateTime;
}
