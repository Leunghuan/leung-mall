package com.leung.mq;

import com.leung.config.OrderOutboxProperties;
import com.leung.config.OrderTimeoutConsumerProperties;
import com.leung.entity.OrderOutbox;
import com.leung.service.OrderTimeoutHandler;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.rocketmq.client.apis.ClientConfiguration;
import org.apache.rocketmq.client.apis.ClientServiceProvider;
import org.apache.rocketmq.client.apis.consumer.FilterExpression;
import org.apache.rocketmq.client.apis.consumer.FilterExpressionType;
import org.apache.rocketmq.client.apis.consumer.SimpleConsumer;
import org.apache.rocketmq.client.apis.message.MessageView;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import javax.annotation.PreDestroy;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Collections;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

/** SimpleConsumer显式receive/ACK；与旧Kafka入口切换分步实施，默认不启动。 */
@Slf4j
@Component
@ConditionalOnProperty(name = "leung.timeout-consumer.enabled", havingValue = "true")
@RequiredArgsConstructor
public class RocketMqTimeoutConsumer implements AutoCloseable {
    private final OrderOutboxProperties connection;
    private final OrderTimeoutConsumerProperties properties;
    private final OrderTimeoutHandler handler;
    private volatile SimpleConsumer consumer;
    private ExecutorService worker;
    private ThreadPoolExecutor processors;
    private final Object lifecycle = new Object();
    private volatile boolean stopping;

    @EventListener(ApplicationReadyEvent.class)
    public void start() {
        synchronized (lifecycle) {
            if (stopping || worker != null) return;
            worker = Executors.newSingleThreadExecutor(job -> daemon(job, "rocketmq-timeout-receiver"));
            worker.submit(this::receiveLoop);
        }
    }

    /** 有消息时整批完成就立即再拉；仅空结果或接收异常时退避，避免空转和故障时刷日志。 */
    private void receiveLoop() {
        while (!stopping && !Thread.currentThread().isInterrupted()) {
            try {
                if (consumeOnce() == 0) Thread.sleep(properties.getPollMs());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (Exception e) {
                log.error("到期检查接收失败，退避后重试", e);
                try { Thread.sleep(properties.getPollMs()); }
                catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
            }
        }
    }

    public synchronized int consumeOnce() throws Exception {
        return properties.isEnabled() && !stopping ? consume(consumer()) : 0;
    }

    /**
     * 一批最多8条，固定4线程处理；整批完成才拉下一批，单实例在途数量最多8条。
     * synchronized只串行化拉取轮次，不阻止处理池并发；绝不能在这个方法上加外层事务。
     */
    public synchronized int consume(SimpleConsumer client) throws Exception {
        if (stopping) return 0;
        List<MessageView> messages = client.receive(properties.getBatchSize(), Duration.ofSeconds(properties.getInvisibleSeconds()));
        if (messages.isEmpty() || stopping) return 0;
        List<Future<?>> pending = new ArrayList<>();
        try {
            for (MessageView message : messages) {
                // 停机期间拒绝接新任务；已领取但未处理的消息不ACK，留给Broker恢复。
                synchronized (lifecycle) {
                    if (stopping) break;
                    pending.add(processors().submit(() -> processOne(client, message)));
                }
            }
            Throwable unexpected = null;
            for (Future<?> future : pending) {
                try { future.get(); }
                catch (ExecutionException e) {
                    log.error("到期处理线程异常，消息保持未确认", e.getCause());
                    unexpected = e.getCause();
                }
                catch (CancellationException e) { log.warn("停机取消未执行任务，消息保持未确认"); }
            }
            // 常规业务异常已由processOne隔离；线程中的未预期错误也要让接收循环感知，且先等完其他任务。
            if (unexpected != null) throw new IllegalStateException("到期批次出现未预期线程错误", unexpected);
        } catch (InterruptedException e) {
            // 停机由close统一等待处理池，不在接收线程中取消整批，给已开始的事务完成机会。
            Thread.currentThread().interrupt();
            throw e;
        }
        return messages.size();
    }

    private void processOne(SimpleConsumer client, MessageView message) {
        if (Thread.currentThread().isInterrupted()) return;
        try {
            if (!message.getTag().filter(OrderOutbox.ORDER_TIMEOUT_CHECK::equals).isPresent()) {
                throw new IllegalArgumentException("到期消费者收到错误Tag");
            }
            String payload = StandardCharsets.UTF_8.decode(message.getBody().asReadOnlyBuffer()).toString();
            // 每个线程调用同一个Spring服务代理，但Spring事务绑定在线程上，订单之间不共享事务。
            if (handler.handle(payload)) {
                if (Thread.currentThread().isInterrupted()) return;
                client.ack(message); // 只ACK这一条，不能等整批成功后统一确认。
                log.info("到期检查已确认：messageId={}", message.getMessageId());
            } else {
                log.warn("订单尚未到期或暂未找到，不ACK等待重投：messageId={}", message.getMessageId());
            }
        } catch (Exception e) {
            // 一条失败不影响其他消息的事务和ACK；失败、无效正文、ACK异常均保留重投。
            log.error("到期检查处理/确认失败，保留重投：messageId={}", message.getMessageId(), e);
        }
    }

    /** 仅在持有lifecycle锁时创建；有界队列加整批等待，不会无限预取堆积任务。 */
    private ThreadPoolExecutor processors() {
        if (processors == null) {
            AtomicInteger sequence = new AtomicInteger();
            processors = new ThreadPoolExecutor(properties.getWorkerThreads(), properties.getWorkerThreads(),
                    0, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(properties.getBatchSize()),
                    job -> daemon(job, "rocketmq-timeout-handler-" + sequence.incrementAndGet()),
                    new ThreadPoolExecutor.AbortPolicy());
        }
        return processors;
    }

    private Thread daemon(Runnable job, String name) {
        Thread thread = new Thread(job, name);
        thread.setDaemon(true);
        return thread;
    }

    private SimpleConsumer consumer() throws Exception {
        if (consumer == null) {
            ClientConfiguration config = ClientConfiguration.newBuilder().setEndpoints(connection.getEndpoints())
                    .enableSsl(connection.isSslEnabled())
                    .setRequestTimeout(Duration.ofMillis(connection.getRequestTimeoutMs())).build();
            SimpleConsumer created = ClientServiceProvider.loadService().newSimpleConsumerBuilder().setClientConfiguration(config)
                    .setConsumerGroup(properties.getGroup()).setAwaitDuration(Duration.ofSeconds(properties.getAwaitSeconds()))
                    .setSubscriptionExpressions(Collections.singletonMap(connection.getTopic(),
                            new FilterExpression(OrderOutbox.ORDER_TIMEOUT_CHECK, FilterExpressionType.TAG))).build();
            synchronized (lifecycle) {
                if (stopping) { created.close(); throw new IllegalStateException("到期消费者已停止"); }
                consumer = created;
            }
        }
        return consumer;
    }

    @PreDestroy
    @Override
    public void close() throws Exception {
        ExecutorService receiver;
        ThreadPoolExecutor handlers;
        synchronized (lifecycle) {
            if (stopping) return;
            stopping = true;
            receiver = worker;
            handlers = processors;
            if (receiver != null) receiver.shutdownNow();
            if (handlers != null) handlers.shutdown();
        }
        try {
            // 先停止拉取，允许已提交任务完成并逐条ACK，再关闭SDK；超时未完成的留给重投。
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(properties.getShutdownSeconds());
            if (handlers != null && !handlers.awaitTermination(properties.getShutdownSeconds(), TimeUnit.SECONDS)) {
                log.warn("到期处理池停机等待超时，未完成消息保留重投");
                forceStop(handlers);
            }
            if (receiver != null) receiver.awaitTermination(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
        } catch (InterruptedException e) {
            if (handlers != null) forceStop(handlers);
            Thread.currentThread().interrupt();
        } finally {
            if (consumer != null) consumer.close();
        }
    }

    private void forceStop(ThreadPoolExecutor handlers) {
        // shutdownNow只取出队列，不会自动完成Future；主动取消避免独立验收调用者一直等待。
        for (Runnable job : handlers.shutdownNow()) {
            if (job instanceof Future<?>) ((Future<?>) job).cancel(false);
        }
    }
}
