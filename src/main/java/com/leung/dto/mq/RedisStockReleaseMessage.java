package com.leung.dto.mq;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/** 已建订单取消后的Redis库存归还待办正文；本步只入库，不执行Redis或发送MQ。 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class RedisStockReleaseMessage {
    /** 每订单唯一归还事件，后续幂等标记必须沿用此订单身份。 */
    private String eventId;
    /** 所有业务编号按字符串保存，避免大整数经过JSON浮点解析丢精度。 */
    private String orderId;
    private String userId;
    /** 来自数据库订单，不能直接信任取消消息传入的券编号。 */
    private String voucherId;
}
