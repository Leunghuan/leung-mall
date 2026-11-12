package com.leung.task;

import com.leung.config.OrderOutboxProperties;
import com.leung.entity.OrderOutbox;
import com.leung.mq.RocketMqTimeoutPublisher;
import com.leung.service.OrderOutboxService;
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

/** 领取提交 → 事务外等待发送确认 → 条件更新结果；允许重复投递，后续消费者必须业务幂等。 */
@Slf4j
@Component
@ConditionalOnProperty(name = "leung.outbox.enabled", havingValue = "true")
@RequiredArgsConstructor
public class OrderOutboxRelay {
    private final OrderOutboxService tasks;
    private final RocketMqTimeoutPublisher publisher;
    private final OrderOutboxProperties properties;
    private ScheduledExecutorService executor;

    @EventListener(ApplicationReadyEvent.class)
    public void start() {
        // 专用单线程，不占用已有对账与库存释放的@Scheduled线程池。
        executor = Executors.newSingleThreadScheduledExecutor(job -> {
            Thread thread = new Thread(job, "order-outbox-relay");
            thread.setDaemon(true);
            return thread;
        });
        executor.scheduleWithFixedDelay(this::pollSafely, 0, properties.getPollMs(), TimeUnit.MILLISECONDS);
    }

    @PreDestroy
    public void stop() { if (executor != null) executor.shutdownNow(); }

    private void pollSafely() {
        try { relayOnce(); }
        catch (Exception e) { log.error("Outbox轮次失败，数据库任务保留等待恢复", e); }
    }

    /** 没有事务注解；每条仅在即将发送时领取。可手动调用此方法进行隔离验收。 */
    public synchronized void relayOnce() {
        if (!properties.isEnabled()) return;
        for (Long id : tasks.candidates()) {
            OrderOutbox event = tasks.claim(id);
            if (event == null) continue;
            String messageId;
            try {
                // 方法返回只代表broker确认，不代表到期检查已经被消费或订单已经取消。
                messageId = publisher.send(event);
            } catch (Exception error) {
                log.warn("Outbox发送失败：eventId={} attempt={}", event.getEventId(), event.getAttempts(), error);
                tasks.failed(event, error);
                continue;
            }
            try {
                if (tasks.succeed(event)) {
                    log.info("Outbox发送已确认：eventId={} messageId={}", event.getEventId(), messageId);
                } else {
                    log.warn("Outbox已发送但租约失效：eventId={}，不覆盖新领取者，可能重发", event.getEventId());
                }
            } catch (Exception error) {
                // 确认与数据库更新之间退出/失败，保留PROCESSING，租约过期认领后会重发。
                // 不能仅凭本地发送成功就丢掉持久任务，也不能把数据库异常当作发送失败重置终态。
                log.error("Outbox发送确认后结果回写失败：eventId={}，等待租约恢复", event.getEventId(), error);
            }
        }
    }
}
