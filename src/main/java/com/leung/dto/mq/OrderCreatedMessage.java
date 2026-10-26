package com.leung.dto.mq;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.io.Serializable;

/**
 * 下单事件。只带"事实 + 标识"，不带实体：
 * 体积小、schema 演进便宜，也避免"消息里的数据比 DB 旧"。
 * 消费方按 orderId 回查权威数据源。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class OrderCreatedMessage implements Serializable {

    private static final long serialVersionUID = 1L;

    /** 幂等键。也是 tb_voucher_order 的主键，三处必须同一个值 */
    private Long orderId;
    private Long userId;
    private Long voucherId;
    private Long createTime;
    /** 首次 Redis 预占的 Unix 毫秒。补发和重试不得改写；旧消息为空时按原 ID 解码。 */
    private Long reservedAt;
    /** 全链路追踪用。L5 加了 TraceId 过滤器之后才有值，现在会是 null */
    private String traceId;

    /** 重试轮次，null/0 = 首次投递。放消息体而不是 header：header 拿到是 byte[] 还要手动转 */
    private Integer retryCount;

    /** 当前轮次，null 当 0 */
    public int round() {
        return retryCount == null ? 0 : retryCount;
    }

    /** 进下一轮重试 */
    public OrderCreatedMessage nextRound() {
        this.retryCount = round() + 1;
        return this;
    }
}
