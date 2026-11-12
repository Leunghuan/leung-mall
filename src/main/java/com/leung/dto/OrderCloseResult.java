package com.leung.dto;

/** 统一关单的处理结果，不是订单status字段的另一套数字状态。 */
public enum OrderCloseResult {
    /** 本次事务完成取消、归还MySQL库存及登记Redis归还任务。 */
    CLOSED,
    /** 数据库已经取消，本次不重复归还库存、不重复登记事件。 */
    ALREADY_CLOSED,
    /** 已支付、已核销或处于退款流程等状态，不能按未支付超时关闭。 */
    NOT_UNPAID,
    /** 仍未支付，但数据库当前时间还没到固定截止时刻。 */
    NOT_EXPIRED,
    /** 订单不存在，后续调用入口自行决定记录异常或重试，服务本身不确认消息。 */
    NOT_FOUND
}
