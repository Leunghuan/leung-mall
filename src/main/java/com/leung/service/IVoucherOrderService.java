package com.leung.service;

import com.leung.dto.Result;
import com.leung.dto.mq.OrderCreatedMessage;
import com.leung.entity.VoucherOrder;
import com.baomidou.mybatisplus.extension.service.IService;

/**
 * <p>
 *  服务类
 * </p>
 *
 */
public interface IVoucherOrderService extends IService<VoucherOrder> {

    /** 秒杀下单：Lua 预占并写入 Redis Stream，返回受理的订单号。 */
    Result seckillVoucher(Long voucherId);

    /** 消费一条下单消息，幂等地落库 */
    void doCreateOrder(OrderCreatedMessage msg);

}
