package com.leung.service;

import cn.hutool.json.JSONUtil;
import com.leung.dto.OrderCloseResult;
import com.leung.dto.mq.OrderTimeoutCheckMessage;
import com.leung.entity.OrderOutbox;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/** 校验消息身份并委托关单事务；返回true才允许ACK，不在本类开启外层事务。 */
@Service
@RequiredArgsConstructor
public class OrderTimeoutHandler {
    private final OrderCloseService closeService;

    public boolean handle(String payload) {
        OrderTimeoutCheckMessage body;
        try { body = JSONUtil.toBean(payload, OrderTimeoutCheckMessage.class); }
        catch (Exception e) { throw new IllegalArgumentException("到期检查正文不是有效JSON", e); }
        if (body == null || body.getOrderId() == null || !body.getOrderId().matches("[1-9][0-9]{0,18}")
                || body.getExpireAt() == null || body.getExpireAt() <= 0) {
            throw new IllegalArgumentException("到期检查消息缺少有效订单号或期限");
        }
        long id;
        try { id = Long.parseLong(body.getOrderId()); }
        catch (NumberFormatException e) { throw new IllegalArgumentException("订单号超出范围", e); }
        if (!(OrderOutbox.ORDER_TIMEOUT_CHECK + ":" + id).equals(body.getEventId())) {
            throw new IllegalArgumentException("到期检查事件身份不匹配");
        }
        // 消息期限仅用于校验格式，不能当成关单依据；统一服务按数据库状态和时钟判断。
        // 调用返回时其Spring事务已经提交，后续ACK失败也可重复进入而不重复归还库存。
        OrderCloseResult result = closeService.closeExpiredOrder(id);
        return result == OrderCloseResult.CLOSED || result == OrderCloseResult.ALREADY_CLOSED
                || result == OrderCloseResult.NOT_UNPAID;
        // 提前到达或订单暂时不存在均不ACK，保留重投；不能把一次未处理当作最终成功。
    }
}
