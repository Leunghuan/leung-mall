package com.leung.task;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.leung.config.OrderPipelineProperties;
import com.leung.dto.mq.OrderCreatedMessage;
import com.leung.entity.OrderReservation;
import com.leung.entity.SeckillVoucher;
import com.leung.entity.VoucherOrder;
import com.leung.mapper.VoucherOrderMapper;
import com.leung.mq.OrderMessageProducer;
import com.leung.service.*;
import com.leung.utils.RedisConstants;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.redis.core.Cursor;
import org.springframework.data.redis.core.ScanOptions;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.LocalDateTime;
import java.util.*;

/**
 * Stream 是日常转投，对账仍保留补发和兜底。
 * Redis 台账发现尚未登记 MySQL 的请求，MySQL 扫描发现台账已过期但仍待处理的请求。
 * 查不到订单只是候选条件：真正补发/终止前，必须在事务内锁定预占记录重新决策。
 */
@Slf4j
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(name = "leung.task.enabled", havingValue = "true", matchIfMissing = true)
public class ReconcileTask {
    private final StringRedisTemplate redis;
    private final ISeckillVoucherService vouchers;
    private final VoucherOrderMapper orders;
    private final RedisReservationStore metadata;
    private final OrderReservationService reservations;
    private final OrderMessageProducer producer;
    private final ReservationReleaseTask releases;
    private final RedissonClient redisson;
    private final OrderPipelineProperties properties;
    private final MeterRegistry metrics;
    private final Clock orderClock;

    @Scheduled(fixedDelayString = "${leung.order.reconcile-delay-ms:30000}")
    public void reconcile() {
        if (!properties.isReconcileEnabled()) return;
        RLock lock = redisson.getLock(RedisConstants.LOCK_RECONCILE_KEY);
        if (!lock.tryLock()) return;
        try {
            List<SeckillVoucher> active = vouchers.list(Wrappers.<SeckillVoucher>lambdaQuery()
                    .gt(SeckillVoucher::getEndTime, LocalDateTime.now(orderClock).minusDays(1)));
            for (SeckillVoucher voucher : active) {
                try {
                    scanLedger(voucher.getVoucherId());
                } catch (Exception e) {
                    log.error("对账单张券失败，继续其余券：voucherId={}", voucher.getVoucherId(), e);
                }
            }
            // 独立扫描持久 PENDING：即使 Redis 台账过期，已登记请求也不能失去收敛机会。
            long cursor = 0;
            List<OrderReservation> batch;
            do {
                batch = reservations.pendingAfter(cursor, properties.getBatchSize());
                for (OrderReservation row : batch) {
                    cursor = row.getOrderId();
                    repair(ReservationMessages.from(row));
                }
            } while (batch.size() == properties.getBatchSize());
            // 对账也推动释放；平时由独立五秒任务处理，Redis 故障不会丢失释放依据。
            releases.releaseOnce();
        } finally {
            if (lock.isHeldByCurrentThread()) lock.unlock();
        }
    }

    private void scanLedger(Long voucherId) {
        String key = RedisConstants.seckillOrderKey(voucherId);
        List<Map.Entry<Object, Object>> chunk = new ArrayList<>();
        // HSCAN 保持分批读取。旧 SET 或损坏 key 会抛错，由单券边界报警后继续。
        try (Cursor<Map.Entry<Object, Object>> scan = redis.opsForHash().scan(key,
                ScanOptions.scanOptions().count(properties.getBatchSize()).build())) {
            while (scan.hasNext()) {
                chunk.add(scan.next());
                if (chunk.size() == properties.getBatchSize()) {
                    reconcileChunk(voucherId, chunk);
                    chunk.clear();
                }
            }
            if (!chunk.isEmpty()) reconcileChunk(voucherId, chunk);
        }
    }

    private void reconcileChunk(Long voucherId, List<Map.Entry<Object, Object>> chunk) {
        List<Long> ids = new ArrayList<>();
        for (Map.Entry<Object, Object> entry : chunk) ids.add(Long.valueOf(entry.getValue().toString()));
        Set<Long> landed = new HashSet<>();
        for (VoucherOrder order : orders.selectList(Wrappers.<VoucherOrder>lambdaQuery().in(VoucherOrder::getId, ids))) {
            landed.add(order.getId());
        }
        for (Map.Entry<Object, Object> entry : chunk) {
            Long orderId = Long.valueOf(entry.getValue().toString());
            if (landed.contains(orderId)) continue;
            try {
                OrderCreatedMessage msg = metadata.find(orderId);
                if (msg == null) {
                    // 升级前只有用户->订单台账，通过旧订单号还原时间，不使用当前补发时间。
                    msg = OrderCreatedMessage.builder().orderId(orderId).voucherId(voucherId)
                            .userId(Long.valueOf(entry.getKey().toString())).build();
                }
                if (orderClock.millis() - ReservationMessages.reservedAt(msg) >= properties.getRepairAfterMs()) {
                    repair(msg);
                }
            } catch (Exception e) {
                log.error("对账读取预占失败，保留台账：orderId={}", orderId, e);
            }
        }
    }

    private void repair(OrderCreatedMessage candidate) {
        try {
            // 这里会重查真实订单并竞争终态；绝不能基于上面的旧查询结果直接还库存。
            OrderCreatedMessage replay = reservations.claimReplay(candidate);
            if (replay == null) return;
            producer.sendCreatedConfirmed(replay);
            metrics.counter("mq_reconcile_repaired_total").increment();
            log.info("对账补发已获 Kafka 确认：orderId={}", replay.getOrderId());
        } catch (Exception e) {
            metrics.counter("mq_reconcile_failure_total").increment();
            // 已领取的补发机会会到期，发送失败后后续轮次仍会再次发现，而不是永久置为已发送。
            log.error("对账补发未完成，保留 PENDING 等待后续轮次：orderId={}", candidate.getOrderId(), e);
        }
    }
}
