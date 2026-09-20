package com.hmdp.service.impl;

import com.hmdp.dto.Result;
import com.hmdp.entity.SeckillVoucher;
import com.hmdp.entity.VoucherOrder;
import com.hmdp.mapper.VoucherOrderMapper;
import com.hmdp.service.ISeckillVoucherService;
import com.hmdp.service.IVoucherOrderService;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.hmdp.utils.RedisIdWorker;
import com.hmdp.utils.RedisLock;
import com.hmdp.utils.UserHolder;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.aop.framework.AopContext;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import javax.annotation.Resource;
import java.time.LocalDateTime;

/**
 * <p>
 *  服务实现类
 * </p>
 *
 * @author 虎哥
 * @since 2021-12-22
 */
@Service
public class VoucherOrderServiceImpl extends ServiceImpl<VoucherOrderMapper, VoucherOrder> implements IVoucherOrderService {

    @Resource
    private ISeckillVoucherService seckillVoucherService;
    @Resource
    private RedisIdWorker redisIdWorker;
    @Resource
    private StringRedisTemplate stringRedisTemplate;
    @Resource
    private RedissonClient redissonClient;

    @Override
    public Result seckillVoucher(Long voucherId) {
        //查询优惠券信息
        SeckillVoucher voucher = seckillVoucherService.getById(voucherId);
        //判断秒杀是否开启
        if (voucher.getBeginTime().isAfter(LocalDateTime.now())){
            return Result.fail("活动还没开启!");
        }
        //判断是否已经结束
        if (voucher.getEndTime().isBefore(LocalDateTime.now())){
            return Result.fail("活动已经结束!");
        }
        //判断秒杀券剩余库存
        if (voucher.getStock()<1){
            return Result.fail("库存不足!");
        }
        Long userId = UserHolder.getUser().getId();
        //获取分布式锁 集群下解决一个用户重复下单并发问题
        //RedisLock redisLock = new RedisLock("order"+userId, stringRedisTemplate);  自己实现的分布式锁
        //boolean isLock = redisLock.tryLock(5L);

        //Redisson提供的分布式锁
        RLock redisLock = redissonClient.getLock("lock:order:"+userId);
        boolean isLock = redisLock.tryLock();
        //判断是否获取成功
        if (!isLock){
            return Result.fail("请勿重复下单");
        }
        try {
            //拿到动态代理对象 解决事务失效问题
            IVoucherOrderService iVoucherOrderService = (IVoucherOrderService) AopContext.currentProxy();
            return iVoucherOrderService.createVoucher(voucherId, userId);
        } finally {
            //释放锁
            redisLock.unlock();
        }

    }
    @Transactional
    public Result createVoucher(Long voucherId,Long userId){
        //查询订单表 实现一人一单
        int count = query().eq("user_id", userId).eq("voucher_id", voucherId).count();
        if (count>0){return Result.fail("只可购买一单!");}
        //扣减库存
        boolean status = seckillVoucherService.update()
                .setSql("stock = stock-1").
                eq("voucher_id", voucherId)
                .gt("stock",0) //乐观锁  线程安全  只要库存大于零就可以扣
                .update();
        //创建订单
        if (!status){
            return Result.fail("库存不足!");
        }
        VoucherOrder voucherOrder = new VoucherOrder();
        long orderId = redisIdWorker.nextId("order");
        voucherOrder.setVoucherId(orderId);
        voucherOrder.setUserId(UserHolder.getUser().getId());
        voucherOrder.setVoucherId(voucherId);
        //订单写入数据库
        save(voucherOrder);
        //返回订单号
        return Result.ok(orderId);
    }
}
