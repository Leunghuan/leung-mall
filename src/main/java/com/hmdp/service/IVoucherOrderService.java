package com.hmdp.service;

import com.hmdp.dto.Result;
import com.hmdp.dto.mq.OrderCreatedMessage;
import com.hmdp.entity.VoucherOrder;
import com.baomidou.mybatisplus.extension.service.IService;

/**
 * <p>
 *  服务类
 * </p>
 *
 * @author 虎哥
 * @since 2021-12-22
 */
public interface IVoucherOrderService extends IService<VoucherOrder> {

    /** 秒杀下单：Lua 预检 + 发事件，不在这里落库 */
    Result seckillVoucher(Long voucherId);

    /** 消费一条下单消息，幂等地落库 */
    void doCreateOrder(OrderCreatedMessage msg);

    /**
     * 取消一条未支付订单：改状态 + 还 DB 库存。只收两个 id，不依赖 MQ 的 DTO。
     * Redis 侧的回滚在事务外单独调（见 OrderCancelConsumer）。
     *
     * @return true 表示真的取消了；false 表示订单不存在或已不是未支付状态
     */
    boolean cancelOrder(Long orderId, Long voucherId);
}
