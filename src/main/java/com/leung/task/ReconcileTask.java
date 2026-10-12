package com.leung.task;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.leung.dto.mq.OrderCreatedMessage;
import com.leung.entity.SeckillVoucher;
import com.leung.entity.VoucherOrder;
import com.leung.mapper.VoucherOrderMapper;
import com.leung.mq.OrderMessageProducer;
import com.leung.service.ISeckillVoucherService;
import com.leung.service.SeckillStockService;
import com.leung.utils.RedisConstants;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.data.redis.core.Cursor;
import org.springframework.data.redis.core.ScanOptions;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import javax.annotation.Resource;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 对账 Job：比对 Redis 预占台账和 DB 订单，把"预占成功但没落库"的单收敛掉。
 *
 * <p>两轮收敛：预占超过 2 分钟还没落库就先补发 order.created（幂等表挡重复）；
 * 超过 10 分钟还在差集里，说明补发也落不了库，回滚 Redis 预占。
 * 一轮就回滚会误伤"消息只是慢"的单，只补发不回滚会让库存被永久占住。
 *
 * <p>它不问是哪条路挂的，只比台账和 DB，所以以后新增失败路径不用改这里。
 */
@Slf4j
@Component
public class ReconcileTask {

    /** RedisIdWorker 的起点：2022-01-01T00:00:00Z */
    private static final long ID_EPOCH_SECOND = 1640995200L;
    /** 预占超过这么久还没落库，才认为消息可能真的丢了 */
    private static final long REPAIR_AFTER_SECOND = 120L;
    /** 补发之后又过了这么久还没落库，判定补发无效 */
    private static final long ROLLBACK_AFTER_SECOND = 600L;
    private static final int SCAN_COUNT = 500;
    private static final int IN_CHUNK = 500;

    @Resource
    private StringRedisTemplate stringRedisTemplate;
    @Resource
    private ISeckillVoucherService seckillVoucherService;
    @Resource
    private VoucherOrderMapper voucherOrderMapper;
    @Resource
    private OrderMessageProducer producer;
    @Resource
    private SeckillStockService seckillStockService;
    @Resource
    private RedissonClient redissonClient;
    @Resource
    private MeterRegistry meterRegistry;

    @Scheduled(fixedDelay = 300_000)
    public void reconcile() {
        RLock lock = redissonClient.getLock(RedisConstants.LOCK_RECONCILE_KEY);
        if (!lock.tryLock()) {
            return;
        }
        try {
            // 只对还没结束或刚结束的券对账：历史券的台账早过期了，每行一次 HSCAN 是白扫
            LocalDateTime since = LocalDateTime.now().minusDays(1);
            List<SeckillVoucher> vouchers = seckillVoucherService.list(
                    Wrappers.<SeckillVoucher>lambdaQuery().gt(SeckillVoucher::getEndTime, since));

            Stat total = new Stat();
            for (SeckillVoucher v : vouchers) {
                total.add(reconcileOne(v.getVoucherId()));
            }

            // 每轮一行报表。按券各打一行的话，1000 张券就是 1000 行
            log.info("对账完成：券 {} 张 预占合计 {} 差异 {} 补发 {} 回滚 {}",
                    vouchers.size(), total.reserved, total.diff, total.repaired, total.rolledBack);

            // 这两个计数是"一共修了多少单"的可观测出口，/actuator/prometheus 上能看到
            meterRegistry.counter("mq_reconcile_repaired_total").increment(total.repaired);
            meterRegistry.counter("mq_reconcile_rolled_back_total").increment(total.rolledBack);
        } finally {
            if (lock.isHeldByCurrentThread()) {
                lock.unlock();
            }
        }
    }

    /** 单张券的对账结果 */
    private static final class Stat {
        int reserved;
        int diff;
        int repaired;
        int rolledBack;

        void add(Stat other) {
            this.reserved += other.reserved;
            this.diff += other.diff;
            this.repaired += other.repaired;
            this.rolledBack += other.rolledBack;
        }
    }

    /** 对账一张券，返回这一张的统计 */
    private Stat reconcileOne(Long voucherId) {
        Stat stat = new Stat();
        Map<Long, Long> ledger = readLedger(voucherId);
        stat.reserved = ledger.size();
        if (ledger.isEmpty()) {
            return stat;
        }

        Set<Long> landed = queryLanded(ledger.values());
        long nowSecond = LocalDateTime.now().toEpochSecond(ZoneOffset.UTC);
        int inFlight = 0;

        for (Map.Entry<Long, Long> entry : ledger.entrySet()) {
            Long orderId = entry.getValue();
            if (landed.contains(orderId)) {
                continue;
            }
            stat.diff++;

            long ageSecond = nowSecond - ((orderId >>> 32) + ID_EPOCH_SECOND);
            if (ageSecond < REPAIR_AFTER_SECOND) {
                inFlight++;
                continue;
            }
            if (ageSecond >= ROLLBACK_AFTER_SECOND) {
                // 必须连台账一起清掉，否则下一轮对账还会再还一次
                if (seckillStockService.reconcileRollback(voucherId, entry.getKey())) {
                    stat.rolledBack++;
                }
            } else {
                // 补发。sendCreated 是异步的，再失败下一轮还会发现它
                producer.sendCreated(OrderCreatedMessage.builder()
                        .orderId(orderId)
                        .userId(entry.getKey())
                        .voucherId(voucherId)
                        .createTime(System.currentTimeMillis())
                        .build());
                stat.repaired++;
            }
        }

        // 有差异的券单独打 WARN，这是需要人看的；没差异的只在上面那行汇总里体现
        if (stat.diff > 0) {
            log.warn("对账发现不一致 voucherId={} 预占={} 落库={} 差异={} 在途={} 补发={} 回滚={}",
                    voucherId, ledger.size(), ledger.size() - stat.diff, stat.diff, inFlight,
                    stat.repaired, stat.rolledBack);
        }
        return stat;
    }

    /** 读预占台账。HSCAN 分批，不用 HGETALL 也不碰 KEYS */
    private Map<Long, Long> readLedger(Long voucherId) {
        Map<Long, Long> ledger = new HashMap<>();
        String key = RedisConstants.seckillOrderKey(voucherId);
        try (Cursor<Map.Entry<Object, Object>> cursor = stringRedisTemplate.opsForHash()
                .scan(key, ScanOptions.scanOptions().count(SCAN_COUNT).build())) {
            while (cursor.hasNext()) {
                Map.Entry<Object, Object> entry = cursor.next();
                try {
                    ledger.put(Long.valueOf(String.valueOf(entry.getKey())),
                            Long.valueOf(String.valueOf(entry.getValue())));
                } catch (NumberFormatException ignore) {
                    log.warn("台账里有非数字字段，跳过：key={} field={}", key, entry.getKey());
                }
            }
        }
        return ledger;
    }

    /** 按 orderId 分批查 DB，返回真实落库的 orderId 集合 */
    private Set<Long> queryLanded(Collection<Long> orderIds) {
        Set<Long> landed = new HashSet<>();
        List<Long> all = new ArrayList<>(orderIds);
        for (int i = 0; i < all.size(); i += IN_CHUNK) {
            List<Long> chunk = all.subList(i, Math.min(i + IN_CHUNK, all.size()));
            List<VoucherOrder> rows = voucherOrderMapper.selectList(Wrappers.<VoucherOrder>lambdaQuery()
                    .in(VoucherOrder::getId, chunk));
            for (VoucherOrder row : rows) {
                landed.add(row.getId());
            }
        }
        return landed;
    }
}
