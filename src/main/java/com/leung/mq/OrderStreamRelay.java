package com.leung.mq;

import com.leung.config.OrderPipelineProperties;
import com.leung.dto.mq.OrderCreatedMessage;
import com.leung.entity.OrderReservation;
import com.leung.service.OrderReservationService;
import com.leung.service.RedisReservationStore;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.PendingMessage;
import org.springframework.data.redis.connection.stream.PendingMessages;
import org.springframework.stereotype.Component;

import javax.annotation.PostConstruct;
import javax.annotation.PreDestroy;
import java.time.Clock;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Stream 只负责可靠转投，业务消费者仍是 Kafka。
 * 先等 broker 确认，再 XACK；两者之间退出可能重投，数据库幂等负责使业务只生效一次。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class OrderStreamRelay {
    private final OrderStreamStore stream;
    private final OrderReservationService reservations;
    private final OrderMessageProducer producer;
    private final OrderPipelineProperties properties;
    private final MeterRegistry metrics;
    private final Clock orderClock;
    private final String consumer = "relay-" + UUID.randomUUID();
    private final AtomicLong pendingGauge = new AtomicLong();
    private final AtomicLong pendingAgeGauge = new AtomicLong();
    private ScheduledExecutorService executor;
    private boolean initialized;
    private String pendingCursor = "0-0";
    private long nextAttemptAt;
    private int failures;

    @PostConstruct
    public void metrics() {
        metrics.gauge("order_stream_pending", pendingGauge);
        metrics.gauge("order_stream_oldest_pending_seconds", pendingAgeGauge);
    }

    @EventListener(ApplicationReadyEvent.class)
    public void start() {
        if (!properties.isRelayEnabled()) return;
        // 专用线程：Kafka 不可用时的同步等待不能占住对账和库存释放的调度线程。
        executor = Executors.newSingleThreadScheduledExecutor(task -> {
            Thread thread = new Thread(task, "order-stream-relay");
            thread.setDaemon(true);
            return thread;
        });
        executor.scheduleWithFixedDelay(this::pollSafely, 0, properties.getRelayPollMs(), TimeUnit.MILLISECONDS);
    }

    @PreDestroy
    public void stop() {
        if (executor != null) executor.shutdownNow();
    }

    private void pollSafely() {
        try {
            relayOnce();
        } catch (Exception e) {
            if (OrderStreamStore.contains(e, "NOGROUP")) initialized = false;
            backoff();
            log.error("Stream 转投轮次失败，保留消息等待重试", e);
        }
    }

    /** 可独立调用，便于演练应用重启、Kafka 确认后尚未 XACK 等窗口。 */
    public synchronized void relayOnce() {
        if (!properties.isRelayEnabled() || orderClock.millis() < nextAttemptAt) return;
        if (!initialized) {
            stream.ensureGroup();
            initialized = true;
        }
        pendingGauge.set(stream.pendingCount());
        PendingMessages page = stream.pending(pendingCursor, properties.getBatchSize());
        if (page.isEmpty()) {
            pendingCursor = "0-0";
        } else {
            for (PendingMessage pending : page) {
                // 分页游标避免第一条坏消息永久挡住其余待确认事件。
                pendingCursor = pending.getIdAsString();
                long idle = Math.min(properties.getRetryMaxMs(), properties.getClaimIdleMs()
                        * (1L << Math.min(4, Math.max(0, pending.getTotalDeliveryCount() - 1))));
                if (pending.getElapsedTimeSinceLastDelivery().toMillis() < idle) continue;
                List<MapRecord<String, String, String>> claimed = stream.claim(consumer, pending.getId(), idle);
                for (MapRecord<String, String, String> record : claimed) {
                    if (!deliver(record)) return;
                    metrics.counter("order_stream_claimed_total").increment();
                }
            }
        }
        // 待确认扫描与新事件读取都保留，失败事件不应阻断新事件的正常处理。
        List<MapRecord<String, String, String>> fresh = stream.read(consumer, properties.getBatchSize());
        if (fresh != null) for (MapRecord<String, String, String> record : fresh) {
            if (!deliver(record)) return;
        }
        PendingMessages oldest = stream.pending("0-0", 1);
        pendingAgeGauge.set(oldest.isEmpty() ? 0 : Math.max(0,
                (orderClock.millis() - Long.parseLong(oldest.get(0).getIdAsString().split("-")[0])) / 1000));
        pendingGauge.set(stream.pendingCount());
        failures = 0;
    }

    private boolean deliver(MapRecord<String, String, String> record) {
        try {
            OrderCreatedMessage msg = RedisReservationStore.fromFields(record.getValue());
            OrderReservation state = reservations.register(msg);
            if (OrderReservation.PENDING.equals(state.getState())) {
                producer.sendCreatedConfirmed(msg);
            }
            // CREATED/REJECTED 已有持久终态，也可结束转投；REJECTED 的释放由独立任务继续。
            stream.acknowledge(record.getId());
            metrics.counter("order_stream_forwarded_total").increment();
            return true;
        } catch (Exception e) {
            metrics.counter("order_stream_failure_total").increment();
            backoff();
            log.error("Stream 事件转投未完成，保留 PEL：id={}", record.getId(), e);
            return false;
        }
    }

    private void backoff() {
        failures = Math.min(failures + 1, 16);
        nextAttemptAt = orderClock.millis() + Math.min(properties.getRetryMaxMs(), 1000L << failures);
    }
}
