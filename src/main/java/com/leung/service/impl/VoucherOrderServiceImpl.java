package com.leung.service.impl;

import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.leung.config.SeckillMetrics;
import com.leung.config.VoucherCache;
import com.leung.dto.Result;
import com.leung.dto.mq.OrderCreatedMessage;
import com.leung.entity.SeckillVoucher;
import com.leung.entity.VoucherOrder;
import com.leung.mapper.VoucherOrderMapper;
import com.leung.service.IVoucherOrderService;
import com.leung.service.OrderReservationService;
import com.leung.service.RedisReservationStore;
import com.leung.utils.RedisIdWorker;
import com.leung.utils.TraceId;
import com.leung.utils.UserHolder;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.dao.DuplicateKeyException;

import javax.annotation.Resource;
import java.time.LocalDateTime;

/**
 * <p>
 *  服务实现类
 * </p>
 *
 * <p>阶段二：请求端 Lua 预占并写 Stream，消费端委托独立事务服务落库。
 *
 * <p>v1 里的 JVM 阻塞队列、单线程消费器、以及为了拿事务代理绕的
 * AopContext.currentProxy() / afterSingletonsInstantiated 全都删掉了：
 * 现在调用方是 OrderCreatedConsumer 这个独立 Bean，Spring 天然给的就是代理，
 * 问题不复存在，而不是"被更漂亮地解决"。
 *
 */
@Slf4j
@Service
public class VoucherOrderServiceImpl extends ServiceImpl<VoucherOrderMapper, VoucherOrder> implements IVoucherOrderService {

    @Resource
    private VoucherCache voucherCache;
    @Resource
    private RedisIdWorker redisIdWorker;
    @Resource
    private SeckillMetrics seckillMetrics;
    @Resource
    private RedisReservationStore reservationStore;
    @Resource
    private OrderReservationService reservationService;

    @Override
    public Result seckillVoucher(Long voucherId) {
        //先校验秒杀活动的时间窗口，不合格就不必去动 Redis 了。券信息走本地缓存，不再每请求打 MySQL
        SeckillVoucher voucher = voucherCache.get(voucherId);
        if (voucher == null){
            seckillMetrics.count(SeckillMetrics.NOT_FOUND);
            return Result.fail("优惠券不存在!");
        }
        LocalDateTime now = LocalDateTime.now();
        if (voucher.getBeginTime().isAfter(now)){
            seckillMetrics.count(SeckillMetrics.NOT_STARTED);
            return Result.fail("秒杀尚未开始!");
        }
        if (voucher.getEndTime().isBefore(now)){
            seckillMetrics.count(SeckillMetrics.ENDED);
            return Result.fail("秒杀已经结束!");
        }
        Long userId = UserHolder.getUser().getId();
        //生成全局唯一ID作为订单ID
        long orderId = redisIdWorker.nextId("order");

        // 同一次 Lua 写预占、台账和待转投事件，避免应用内存成为唯一的发送依据。
        Long r = reservationStore.reserve(voucherId, userId, orderId, TraceId.current());

        if (r == null) {
            seckillMetrics.count(SeckillMetrics.BUSY);
            return Result.fail("系统繁忙，请重试");
        }
        if (r == 1){
            seckillMetrics.count(SeckillMetrics.SOLD_OUT);
            return Result.fail("库存不足!");
        }
        if (r == 2){
            seckillMetrics.count(SeckillMetrics.DUPLICATE);
            return Result.fail("请勿重复下单!");
        }
        seckillMetrics.count(SeckillMetrics.SUCCESS);

        // 返回仅表示受理；即使转投尚未运行，结果查询也可读取 Redis 中的本人元数据。
        return Result.ok(orderId);
    }

    /**
     * 此方法故意没有事务：create 的事务代理返回异常时，回滚已完成，才可重新查询分类。
     * 不能在一个已经失败的事务内捕获唯一键异常、继续写 REJECTED。
     */
    @Override
    public void doCreateOrder(OrderCreatedMessage msg) {
        try {
            reservationService.create(msg);
        } catch (DuplicateKeyException conflict) {
            if (!reservationService.resolveDuplicate(msg)) throw conflict;
        }
    }

}
