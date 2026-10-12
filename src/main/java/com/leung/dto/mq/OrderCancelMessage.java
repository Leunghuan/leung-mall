package com.leung.dto.mq;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.io.Serializable;

/** 超时未支付取消事件。只带三个 id，状态从 DB 取，避免消息里的状态比 DB 旧 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class OrderCancelMessage implements Serializable {

    private static final long serialVersionUID = 1L;

    private Long orderId;
    private Long userId;
    private Long voucherId;
}
