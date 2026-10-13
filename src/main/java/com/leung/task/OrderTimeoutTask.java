package com.leung.task;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.leung.dto.mq.OrderCancelMessage;
import com.leung.entity.VoucherOrder;
import com.leung.mapper.VoucherOrderMapper;
import com.leung.mq.OrderMessageProducer;
import com.leung.utils.RedisConstants;
import lombok.extern.slf4j.Slf4j;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import javax.annotation.Resource;
import java.util.List;

/**
 * 超时未支付订单的扫单任务。
 *
 * <p>用扫表不用延时消息：不引组件、可回溯（随时能查还有多少超时单），代价是分钟级精度。
 * 多实例下 @Scheduled 会各跑一遍，所以用 Redisson 锁兜住：拿不到就跳过，不排队。
 *
 * <p><b>超时判断交给 MySQL 的 NOW()，不要用 Java 的 LocalDateTime.now()。</b>
 * 这不是风格问题，是这里曾经有过的一个真 Bug：
 *
 * <pre>
 *   原写法：LocalDateTime deadline = LocalDateTime.now().minusMinutes(15);
 *           ... .lt(VoucherOrder::getCreateTime, deadline)
 * </pre>
 *
 * <p>宿主机的 JVM 时区是 Asia/Shanghai，而列值是 MySQL 按自己的时区解释后存下来的
 * （连接串上写着 serverTimezone=UTC）。两边一旦差 8 小时，create_time 就永远小于
 * "现在减 15 分钟"，于是<b>刚下的单在 1 分钟内被判超时取消</b>——实测 11:43:08 下单、
 * 11:43:29 被置为已取消并还了库存。压测时表现为订单数对不上库存。
 *
 * <p>用 {@code NOW() - INTERVAL n MINUTE} 之后，比较的左右两边都来自数据库同一个时钟，
 * 不再跨越 JVM 与 DB 的时区边界。
 *
 * <p><b>压测时用 {@code leung.task.enabled=false} 关掉。</b>它每 60 秒扫一遍 status=1 的
 * 订单并取消超时的，而压测要的正是"刚下单的订单原样留在库里"的干净状态。
 * 开关默认 true，只影响显式关闭的那次运行。
 */
@Slf4j
@Component
@ConditionalOnProperty(name = "leung.task.enabled", havingValue = "true", matchIfMissing = true)
public class OrderTimeoutTask {

    /** 未支付保持多久算超时 */
    private static final int TIMEOUT_MINUTES = 15;
    /** 每轮最多处理多少单，避免一次锁太多行 */
    private static final int BATCH = 500;

    @Resource
    private VoucherOrderMapper voucherOrderMapper;
    @Resource
    private OrderMessageProducer producer;
    @Resource
    private RedissonClient redissonClient;

    @Scheduled(fixedDelay = 60_000)
    public void scanTimeoutOrders() {
        RLock lock = redissonClient.getLock(RedisConstants.LOCK_ORDER_TIMEOUT_KEY);
        if (!lock.tryLock()) {
            return;
        }
        try {
            // status = 1 是未支付，走 idx_status_create(status, create_time)。
            // 超时线由 DB 自己算：NOW() 和 create_time 同源，不受 JVM 时区影响。
            List<VoucherOrder> list = voucherOrderMapper.selectList(Wrappers.<VoucherOrder>lambdaQuery()
                    .eq(VoucherOrder::getStatus, 1)
                    .apply("create_time < NOW() - INTERVAL " + TIMEOUT_MINUTES + " MINUTE")
                    .orderByAsc(VoucherOrder::getCreateTime)
                    .last("LIMIT " + BATCH));

            if (list.isEmpty()) {
                return;
            }
            for (VoucherOrder o : list) {
                producer.sendCancel(new OrderCancelMessage(o.getId(), o.getUserId(), o.getVoucherId()));
            }
            log.info("超时扫单：发出 {} 条取消消息（status=1 且 create_time 早于 {} 分钟前）",
                    list.size(), TIMEOUT_MINUTES);
        } finally {
            if (lock.isHeldByCurrentThread()) {
                lock.unlock();
            }
        }
    }
}
