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
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import javax.annotation.Resource;
import java.time.LocalDateTime;
import java.util.List;

/**
 * 超时未支付订单的扫单任务。
 *
 * <p>用扫表不用延时消息：不引组件、可回溯（随时能查还有多少超时单），代价是分钟级精度。
 * 多实例下 @Scheduled 会各跑一遍，所以用 Redisson 锁兜住：拿不到就跳过，不排队。
 */
@Slf4j
@Component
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
            LocalDateTime deadline = LocalDateTime.now().minusMinutes(TIMEOUT_MINUTES);
            // status = 1 是未支付，走 idx_status_create(status, create_time)
            List<VoucherOrder> list = voucherOrderMapper.selectList(Wrappers.<VoucherOrder>lambdaQuery()
                    .eq(VoucherOrder::getStatus, 1)
                    .lt(VoucherOrder::getCreateTime, deadline)
                    .orderByAsc(VoucherOrder::getCreateTime)
                    .last("LIMIT " + BATCH));

            if (list.isEmpty()) {
                return;
            }
            for (VoucherOrder o : list) {
                producer.sendCancel(new OrderCancelMessage(o.getId(), o.getUserId(), o.getVoucherId()));
            }
            log.info("超时扫单：发出 {} 条取消消息（status=1 且 create_time < {}）", list.size(), deadline);
        } finally {
            if (lock.isHeldByCurrentThread()) {
                lock.unlock();
            }
        }
    }
}
