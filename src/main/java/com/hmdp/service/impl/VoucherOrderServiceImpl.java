package com.hmdp.service.impl;

import com.hmdp.dto.Result;
import com.hmdp.entity.SeckillVoucher;
import com.hmdp.entity.VoucherOrder;
import com.hmdp.mapper.VoucherOrderMapper;
import com.hmdp.service.ISeckillVoucherService;
import com.hmdp.service.IVoucherOrderService;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.hmdp.utils.RedisIdWorker;
import com.hmdp.utils.UserHolder;
import org.springframework.aop.framework.AopContext;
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
        synchronized (userId.toString().intern()) {  //拿到动态代理对象 解决事务失效问题
            IVoucherOrderService iVoucherOrderService = (IVoucherOrderService) AopContext.currentProxy();
            return iVoucherOrderService.createVoucher(voucherId, userId);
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
