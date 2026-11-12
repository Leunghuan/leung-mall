package com.leung.task;

import com.leung.config.OrderPipelineProperties;
import com.leung.entity.OrderReservation;
import com.leung.service.OrderReservationService;
import com.leung.service.SeckillStockService;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import java.util.List;

/** 未建单REJECTED预占的释放任务；已建订单取消由独立RedisStockReleaseTask处理，两者不能混用。 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ReservationReleaseTask {
    private final OrderReservationService reservations;
    private final SeckillStockService stock;
    private final RedissonClient redisson;
    private final OrderPipelineProperties properties;
    private final MeterRegistry metrics;

    @Scheduled(fixedDelayString = "${leung.order.release-delay-ms:5000}")
    public void releaseOnce() {
        if (!properties.isReleaseEnabled()) return;
        RLock lock = redisson.getLock("lock:reservation-release");
        if (!lock.tryLock()) return;
        try {
            long cursor = 0;
            List<OrderReservation> batch;
            do {
                batch = reservations.releasesAfter(cursor, properties.getBatchSize());
                for (OrderReservation row : batch) {
                    cursor = row.getOrderId();
                    try {
                        long outcome = stock.reconcileRollback(row.getVoucherId(), row.getUserId(), row.getOrderId());
                        // 0 表示已释放或台账已属于新订单；2 表示库存已过期。两者都不再加库存。
                        reservations.released(row.getOrderId());
                        metrics.counter("order_reservation_release_total", "result", String.valueOf(outcome)).increment();
                    } catch (Exception e) {
                        // 即使这里的失败状态写入也失败，原 PENDING 仍在，下轮仍能发现。
                        log.error("释放失败，保留持久任务：orderId={}", row.getOrderId(), e);
                        metrics.counter("order_reservation_release_failure_total").increment();
                        reservations.releaseFailed(row, e);
                    }
                }
            } while (batch.size() == properties.getBatchSize());
        } finally {
            if (lock.isHeldByCurrentThread()) lock.unlock();
        }
    }
}
