package com.leung.task;

import com.leung.config.StockReleaseProperties;
import com.leung.entity.OrderOutbox;
import com.leung.service.OrderOutboxService;
import com.leung.service.RedisStockReleaseExecutor;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import javax.annotation.PreDestroy;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/** 已建订单的持久库存归还任务，不替换阶段二REJECTED预占释放，也不发送MQ。 */
@Slf4j
@Component
@ConditionalOnProperty(name = "leung.stock-release.enabled", havingValue = "true", matchIfMissing = true)
@RequiredArgsConstructor
public class RedisStockReleaseTask {
    private final OrderOutboxService tasks;
    private final RedisStockReleaseExecutor executor;
    private final StockReleaseProperties properties;
    private ScheduledExecutorService worker;

    @EventListener(ApplicationReadyEvent.class)
    public void start() {
        worker = Executors.newSingleThreadScheduledExecutor(job -> {
            Thread thread = new Thread(job, "redis-stock-release");
            thread.setDaemon(true);
            return thread;
        });
        worker.scheduleWithFixedDelay(this::pollSafely, 0, properties.getPollMs(), TimeUnit.MILLISECONDS);
    }

    @PreDestroy
    public void stop() { if (worker != null) worker.shutdownNow(); }

    private void pollSafely() {
        try { releaseOnce(); }
        catch (Exception error) { log.error("库存归还轮次失败，保留数据库任务等待恢复", error); }
    }

    /** 领取事务先提交，Redis操作在事务外；不让一次网络等待占住数据库行锁。 */
    public synchronized void releaseOnce() {
        if (!properties.isEnabled()) return;
        for (Long id : tasks.candidates(OrderOutbox.REDIS_STOCK_RELEASE)) {
            OrderOutbox event = tasks.claim(id, OrderOutbox.REDIS_STOCK_RELEASE);
            if (event == null) continue;
            long result;
            try { result = executor.release(event); }
            catch (Exception error) {
                log.warn("Redis库存归还失败：eventId={} attempt={}", event.getEventId(), event.getAttempts(), error);
                tasks.failed(event, error);
                continue;
            }
            try {
                if (tasks.succeed(event)) log.info("库存归还任务已完成：eventId={} result={}", event.getEventId(), result);
                else log.warn("Redis已处理但租约失效，保留任务恢复：eventId={}", event.getEventId());
            } catch (Exception error) {
                // Redis成功但MySQL未确认：租约到期重领，Lua读标记，不会再加库存。
                log.error("Redis已处理，数据库确认失败，等待租约恢复：eventId={}", event.getEventId(), error);
            }
        }
    }
}
