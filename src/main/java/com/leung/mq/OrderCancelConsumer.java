package com.leung.mq;

import cn.hutool.json.JSONUtil;
import com.leung.constant.KafkaTopics;
import com.leung.dto.mq.OrderCancelMessage;
import com.leung.service.IVoucherOrderService;
import com.leung.service.SeckillStockService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.support.Acknowledgment;
import org.springframework.stereotype.Component;

import javax.annotation.Resource;

/**
 * 超时取消事件的消费端。
 *
 * <p>DB 改动在事务里，Redis 回滚在事务外：事务是方法返回之后才提交的，
 * 把 Redis 操作写进事务内部，事务回滚时 Redis 已经改完了，两边永久错位。
 */
@Slf4j
@Component
public class OrderCancelConsumer {

    @Resource
    private IVoucherOrderService voucherOrderService;
    @Resource
    private SeckillStockService seckillStockService;

    @KafkaListener(topics = KafkaTopics.ORDER_CANCEL, autoStartup = "${leung.order.consumer-enabled:true}")
    public void onMessage(String payload, Acknowledgment ack) {
        OrderCancelMessage msg = JSONUtil.toBean(payload, OrderCancelMessage.class);

        // 事务内：改状态 + 还 DB 库存。false 说明已支付或已取消，什么都不用做
        boolean cancelled = voucherOrderService.cancelOrder(msg.getOrderId(), msg.getVoucherId());

        if (cancelled) {
            // 事务外：还 Redis 库存
            boolean rolledBack = seckillStockService.rollbackReservation(msg.getVoucherId());
            if (rolledBack) {
                log.info("订单超时已取消：orderId={} userId={} voucherId={}",
                        msg.getOrderId(), msg.getUserId(), msg.getVoucherId());
            } else {
                // 库存 key 已过期（活动结束或被清过），DB 侧已经还了，不用补偿
                log.warn("订单已取消，但 Redis 库存 key 不存在，跳过回滚：voucherId={}", msg.getVoucherId());
            }
        } else {
            log.info("订单不处于未支付状态，跳过取消：orderId={}", msg.getOrderId());
        }

        ack.acknowledge();
    }
}
