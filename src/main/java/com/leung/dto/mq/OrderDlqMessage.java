package com.leung.dto.mq;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.io.Serializable;

/**
 * 死信信封。表里要 originalTopic 和 errorMsg，原始下单事件里没有这两样，
 * 包一层之后消费者拿到就能直接 insert。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class OrderDlqMessage implements Serializable {

    private static final long serialVersionUID = 1L;

    /** 幂等键 */
    private Long orderId;

    /** 从哪个 topic 失败的：order.created / order.retry */
    private String originalTopic;

    /** 原始消息体，原样留着，人工重投时直接复用 */
    private String payload;

    /** 失败原因摘要 */
    private String errorMsg;

    /** 放弃时已经重试了几轮 */
    private Integer retryCount;
}
