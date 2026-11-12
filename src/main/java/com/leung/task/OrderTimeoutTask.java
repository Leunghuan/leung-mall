package com.leung.task;

import com.leung.config.OrderTimeoutScanProperties;
import com.leung.dto.OrderCloseResult;
import com.leung.entity.VoucherOrder;
import com.leung.mapper.VoucherOrderMapper;
import com.leung.service.OrderCloseService;
import com.leung.utils.RedisConstants;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import javax.annotation.PreDestroy;
import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.*;

/**
 * 每五分钟扫描兜底；直接委托统一关单，不再经Kafka转发，Kafka不可用不影响扫描关单。
 * 专用线程避免大积压阻塞阶段二的对账调度；分布式锁仅减少重复扫描，正确性仍靠数据库条件与事务。
 */
@Slf4j
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(name = "leung.task.enabled", havingValue = "true", matchIfMissing = true)
public class OrderTimeoutTask implements AutoCloseable {
    private final VoucherOrderMapper orders;
    private final OrderCloseService closeService;
    private final RedissonClient redisson;
    private final OrderTimeoutScanProperties properties;
    private ScheduledExecutorService worker;

    @EventListener(ApplicationReadyEvent.class)
    public void start() {
        worker = Executors.newSingleThreadScheduledExecutor(job -> {
            Thread thread = new Thread(job, "order-timeout-scan");
            thread.setDaemon(true); return thread;
        });
        // fixedDelay从本轮结束起算；首次也等五分钟，避免启动瞬间扫历史积压。
        worker.scheduleWithFixedDelay(this::scanTimeoutOrders, properties.getTimeoutScanDelayMs(),
                properties.getTimeoutScanDelayMs(), TimeUnit.MILLISECONDS);
    }

    public void scanTimeoutOrders() {
        RLock lock = redisson.getLock(RedisConstants.LOCK_ORDER_TIMEOUT_KEY);
        boolean acquired = false;
        try {
            acquired = lock.tryLock(); // 不指定固定租期，Redisson看门狗续租；拿不到直接跳过。
            if (acquired) scanDueOrders();
        } catch (Exception e) {
            log.error("超时扫描失败，下一轮重新检查未支付订单", e);
        } finally {
            try { if (acquired && lock.isHeldByCurrentThread()) lock.unlock(); }
            catch (Exception e) { log.warn("超时扫描锁释放失败，等待锁恢复", e); }
        }
    }

    /** 不包外层事务，每个订单单独提交。公开方法用于隔离验收，正式调度必须经分布式锁入口。 */
    public int scanDueOrders() {
        LocalDateTime cutoff = orders.databaseNow();
        if (cutoff == null) throw new IllegalStateException("扫描未取得数据库时间");
        LocalDateTime cursorTime = null;
        Long cursorId = null;
        int attempted = 0, closed = 0, failed = 0;
        while (!Thread.currentThread().isInterrupted()) {
            List<VoucherOrder> page = orders.expiredPage(cutoff, cursorTime, cursorId, properties.getTimeoutScanBatchSize());
            if (page.isEmpty()) break;
            for (VoucherOrder candidate : page) {
                if (Thread.currentThread().isInterrupted()) return attempted;
                attempted++;
                try {
                    // 候选被查询后可能已经支付/被消息关闭，服务必须重新检查状态和当前数据库时间。
                    if (closeService.closeExpiredOrder(candidate.getId()) == OrderCloseResult.CLOSED) closed++;
                } catch (Exception e) {
                    // 单条坏数据不阻塞后面的页；不删除失败订单，下轮从头扫仍会重试它。
                    failed++;
                    log.error("超时扫描单条失败，保留下轮重试：orderId={}", candidate.getId(), e);
                }
            }
            VoucherOrder last = page.get(page.size() - 1);
            cursorTime = last.getExpireAt(); cursorId = last.getId();
            if (page.size() < properties.getTimeoutScanBatchSize()) break;
        }
        log.info("超时扫描完成：检查={} 本次关闭={} 失败={} 固定截止时刻={}", attempted, closed, failed, cutoff);
        return attempted;
    }

    @PreDestroy
    @Override public void close() { if (worker != null) worker.shutdownNow(); }
}
