package com.leung.dto.mq;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 到期检查事件的JSON正文，目前只存入Outbox，后续投递器再将它发给RocketMQ。
 * 事件只表达“届时检查这张订单”，消费者仍须查询数据库判断是否应该取消。
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class OrderTimeoutCheckMessage {
    /** 稳定事件号；发送重试时沿用，不使用每次发送产生的MQ messageId。 */
    private String eventId;
    /** 订单号按字符串序列化，避免经过JavaScript或其他浮点数解析时丢失大整数精度。 */
    private String orderId;
    /** 固定付款截止时刻的Unix毫秒，不是“从本次发送起再等十五分钟”。 */
    private Long expireAt;
}
