package com.leung.service.impl;

import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.leung.config.SeckillMetrics;
import com.leung.config.VoucherCache;
import com.leung.constant.KafkaTopics;
import com.leung.dto.Result;
import com.leung.dto.mq.OrderCreatedMessage;
import com.leung.entity.MqConsumeLog;
import com.leung.entity.SeckillVoucher;
import com.leung.entity.VoucherOrder;
import com.leung.mapper.MqConsumeLogMapper;
import com.leung.mapper.VoucherOrderMapper;
import com.leung.mq.OrderMessageProducer;
import com.leung.service.ISeckillVoucherService;
import com.leung.service.IVoucherOrderService;
import com.leung.utils.RedisConstants;
import com.leung.utils.RedisIdWorker;
import com.leung.utils.TraceId;
import com.leung.utils.UserHolder;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import javax.annotation.Resource;
import java.time.LocalDateTime;
import java.util.Arrays;

/**
 * <p>
 *  服务实现类
 * </p>
 *
 * <p>v2 里这个类分两半：
 * {@link #seckillVoucher} 是生产端（Lua 预检 + 发事件），
 * {@link #doCreateOrder} 是消费端（幂等落库）。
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
    private ISeckillVoucherService seckillVoucherService;
    @Resource
    private VoucherCache voucherCache;
    @Resource
    private RedisIdWorker redisIdWorker;
    @Resource
    private StringRedisTemplate stringRedisTemplate;
    @Resource
    private OrderMessageProducer orderMessageProducer;
    @Resource
    private MqConsumeLogMapper consumeLogMapper;
    @Resource
    private SeckillMetrics seckillMetrics;

    private static final DefaultRedisScript<Long> SECKILL_SCRIPT;
    static {
        //初始化Lua脚本
        SECKILL_SCRIPT = new DefaultRedisScript<>();
        SECKILL_SCRIPT.setLocation(new ClassPathResource("seckill.lua"));
        SECKILL_SCRIPT.setResultType(Long.class);
    }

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

        //Lua 脚本保证"判库存 + 判重复 + 扣库存 + 记录预占"四步原子。
        //两个 key 走 KEYS（v1 传的是空列表、全塞 ARGV，Redis Cluster 下会 CROSSSLOT）
        Long r = stringRedisTemplate.execute(SECKILL_SCRIPT,
                Arrays.asList(RedisConstants.seckillStockKey(voucherId),
                              RedisConstants.seckillOrderKey(voucherId)),
                userId.toString(),
                String.valueOf(orderId),
                String.valueOf(RedisConstants.SECKILL_ORDER_TTL));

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

        //traceId 跟消息走：消费者在另一个线程，ThreadLocal 带不过去
        orderMessageProducer.sendCreated(OrderCreatedMessage.builder()
                .orderId(orderId)
                .userId(userId)
                .voucherId(voucherId)
                .createTime(System.currentTimeMillis())
                .traceId(TraceId.current())
                .build());

        //返回订单号（订单由消费者异步落库）
        return Result.ok(orderId);
    }

    /**
     * 消费一条下单消息，幂等地落库。
     *
     * <p>幂等记录必须和业务在同一个事务里：拆开的话，"幂等记录提交了但业务失败"会让重试被
     * 误判成重复消费，订单永久丢失。抛出的 DuplicateKeyException 由消费者当成"已处理"。
     */
    @Transactional(rollbackFor = Exception.class)
    @Override
    public void doCreateOrder(OrderCreatedMessage msg) {

        //① 幂等闸门。撞联合唯一索引 uk_msg_id 说明这条消息处理过了
        consumeLogMapper.insert(new MqConsumeLog()
                .setMsgId(String.valueOf(msg.getOrderId()))
                .setTopic(KafkaTopics.ORDER_CREATED));

        //② 扣 DB 库存。Redis 只是预检，这里才是事实源上的扣减
        boolean deducted = seckillVoucherService.update()
                .setSql("stock = stock - 1")
                .eq("voucher_id", msg.getVoucherId())
                .gt("stock", 0)   //乐观锁：库存大于 0 才扣得动
                .update();
        if (!deducted) {
            //Redis 预占成功但 DB 没库存 —— 数据不一致，必须抛出去让重试，也要让对账 Job 发现
            throw new IllegalStateException("DB 库存不足，Redis 预占需回滚：orderId=" + msg.getOrderId());
        }

        //③ 落订单。id 必须是消息里带过来的 orderId：用户手里的订单号、表 id、台账里的 orderId 三处同值，对账才成立
        VoucherOrder order = new VoucherOrder();
        order.setId(msg.getOrderId());
        order.setUserId(msg.getUserId());
        order.setVoucherId(msg.getVoucherId());
        save(order);   //撞 联合唯一索引uk_user_voucher 抛 DuplicateKeyException
    }

    /**
     * 取消一条未支付订单。
     *
     * <p>幂等闸门就是 WHERE status = 1：已支付、已核销、已取消的都改不动，所以重复投递安全。
     * DB 库存也要还 —— 只还 Redis 会让两边永久错位。
     */
    @Transactional(rollbackFor = Exception.class)
    @Override
    public boolean cancelOrder(Long orderId, Long voucherId) {
        boolean updated = update()
                .set("status", 4)                          // 4 = 已取消
                .set("cancel_time", LocalDateTime.now())
                .eq("id", orderId)
                .eq("status", 1)                           // 1 = 未支付
                .update();
        if (!updated) {
            return false;
        }

        seckillVoucherService.update()
                .setSql("stock = stock + 1")
                .eq("voucher_id", voucherId)
                .update();
        return true;
    }
}
