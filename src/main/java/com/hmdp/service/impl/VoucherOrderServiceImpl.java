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
import lombok.extern.slf4j.Slf4j;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.context.ApplicationContext;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import javax.annotation.Resource;
import java.time.LocalDateTime;
import java.util.Collections;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;


/**
 * <p>
 *  服务实现类
 * </p>
 *
 * @author 虎哥
 * @since 2021-12-22
 */
@Slf4j
@Service
public class VoucherOrderServiceImpl extends ServiceImpl<VoucherOrderMapper, VoucherOrder> implements IVoucherOrderService, SmartInitializingSingleton {

    @Resource
    private ISeckillVoucherService seckillVoucherService;
    @Resource
    private RedisIdWorker redisIdWorker;
    @Resource
    private StringRedisTemplate stringRedisTemplate;
    @Resource
    private RedissonClient redissonClient;

    //初始化LUA脚本
    private static final DefaultRedisScript<Long> SECKILL_SCRIPT;
    static {
        //初始化Lua脚本
        SECKILL_SCRIPT = new DefaultRedisScript<>();
        SECKILL_SCRIPT.setLocation(new ClassPathResource("seckill.lua"));
        SECKILL_SCRIPT.setResultType(Long.class);
    }

    private final BlockingQueue<VoucherOrder> orderTasks = new ArrayBlockingQueue<>(1024*1024);
    private  final ExecutorService SECKILL_ORDER_EXECUTOR = Executors.newSingleThreadExecutor();
    private IVoucherOrderService iVoucherOrderService;

    @Resource
    private ApplicationContext applicationContext;

    /**
     * 取"自己的代理对象"这件事，不能放在 @PostConstruct 里做：
     * AopContext.currentProxy() 读的是 AopContext 内部的 ThreadLocal，而它只在"正在通过代理调用某个方法"的
     * 那一小段时间里才有值（由 JdkDynamicAopProxy / CglibAopProxy 在 exposeProxy=true 时塞进去）。
     * @PostConstruct 执行时：① 本 Bean 的代理根本还没生成（代理是在 initializeBean 之后的
     * postProcessAfterInitialization 阶段才包出来的）；② 当前线程也没有任何 AOP 调用在上下文中。
     * 所以必然抛 IllegalStateException: Cannot find current proxy —— 即使已经配了 exposeProxy = true。
     *
     * 改用 afterSingletonsInstantiated()：它在所有单例都创建完成之后被调用，
     * 此时容器里的 singleton 已经是包装好的事务代理，getBean 拿到的就是它。
     */
    @Override
    public void afterSingletonsInstantiated() {
        //启动时就取出自己的动态代理对象：异步线程要用它调 createVoucher，否则 @Transactional 会失效
        iVoucherOrderService = applicationContext.getBean(IVoucherOrderService.class);
        SECKILL_ORDER_EXECUTOR.submit(new VoucherOrderHandler());
    }

    private  class VoucherOrderHandler implements Runnable{
        @Override
        public void run() {
            while (true){
                //获取阻塞队列里订单信息
                try {
                    VoucherOrder voucherOrder = orderTasks.take();
                    handlerVoucherOrder(voucherOrder);
                } catch (Exception e) {
                     log.error("处理订单异常",e);
                }
            }
        }
    }
    private void handlerVoucherOrder(VoucherOrder voucherOrder) throws InterruptedException {
        Long userId = voucherOrder.getUserId();
        //获取分布式锁 集群下解决一个用户重复下单并发问题
        //Redisson提供的分布式锁
        RLock redisLock = redissonClient.getLock("lock:order:"+userId);
        //无参 tryLock() 是"不等待、抢不到就返回 false"，会把订单直接丢掉；这里给 5 秒等待时间
        boolean isLock = redisLock.tryLock(5, TimeUnit.SECONDS);
        //判断是否获取成功
        if (!isLock){
            log.warn("获取下单锁失败，订单被丢弃：userId={}, voucherId={}",
                    userId, voucherOrder.getVoucherId());
            return;
        }
        try {
            iVoucherOrderService.createVoucher(voucherOrder);
        } finally {
            //释放锁前校验"锁是不是自己的"，避免误删别人刚抢到的锁
            if (redisLock.isHeldByCurrentThread()) {
                redisLock.unlock();
            }
        }
    }

    @Override
    public Result seckillVoucher(Long voucherId) {
        //先校验秒杀活动的时间窗口，不合格就不必去动 Redis 了
        SeckillVoucher voucher = seckillVoucherService.getById(voucherId);
        if (voucher == null){
            return Result.fail("优惠券不存在!");
        }
        LocalDateTime now = LocalDateTime.now();
        if (voucher.getBeginTime().isAfter(now)){
            return Result.fail("秒杀尚未开始!");
        }
        if (voucher.getEndTime().isBefore(now)){
            return Result.fail("秒杀已经结束!");
        }
        Long userId = UserHolder.getUser().getId();
        //Lua 脚本保证"判库存 + 判重复 + 扣库存 + 记录用户"四步原子的
        long execute = stringRedisTemplate.execute(SECKILL_SCRIPT, Collections.emptyList(), voucherId.toString(), userId.toString());
        if (execute==1){
            return Result.fail("库存不足!");
        }if (execute==2){
            return Result.fail("请勿重复下单!");
        }
        //TODO 后期改用RabbitMQ消息队列实现异步下单  改Kafka
        //结果为0 创建订单 订单保存到阻塞队列  java提供的阻塞队列受到JVM的内存的限制 有内存溢出的风险
        VoucherOrder voucherOrder = new VoucherOrder();
        long orderId = redisIdWorker.nextId("order");
        voucherOrder.setId(orderId);
        voucherOrder.setUserId(userId);
        voucherOrder.setVoucherId(voucherId);
        orderTasks.add(voucherOrder);
        //返回订单号（订单由后台单线程异步落库）
        return Result.ok(orderId);
    }

    @Transactional
    public void createVoucher(VoucherOrder voucherOrder){
        Long userId = voucherOrder.getUserId();
        Long voucherId = voucherOrder.getVoucherId();
        //查询订单表 实现一人一单
        int count = query().eq("user_id", userId).eq("voucher_id", voucherId).count();
        if (count>0){
            log.info("只可购买一单!");
            return;
        }
        //扣减库存
        boolean status = seckillVoucherService.update()
                .setSql("stock = stock-1").
                eq("voucher_id", voucherId)
                .gt("stock",0) //乐观锁  线程安全  只要库存大于零就可以扣
                .update();
        //创建订单
        if (!status){
            log.info("库存不足!");
            return;
        }
        //订单写入数据库
        save(voucherOrder);
    }
    /*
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
    *
    /*@Transactional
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
    }*/
}
