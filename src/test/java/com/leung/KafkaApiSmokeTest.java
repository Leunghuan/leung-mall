package com.leung;

import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.common.TopicPartition;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.config.TopicBuilder;
import org.springframework.kafka.core.KafkaOperations;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;
import org.springframework.kafka.listener.SeekToCurrentErrorHandler;
import org.springframework.kafka.support.Acknowledgment;
import org.springframework.util.backoff.BackOffExecution;
import org.springframework.util.backoff.ExponentialBackOff;

import java.lang.reflect.Method;

import static org.junit.jupiter.api.Assertions.*;

/**
 * D0 冒烟：只验证「第 2 周要用的 Kafka API 在当前依赖版本下存在」。
 * 不起 Spring 上下文，不连任何中间件，离线可跑。
 * 目的是把「网上那段代码在 2.7+ 能跑、在你这儿编译不过」提前排掉。
 */
class KafkaApiSmokeTest {

    @Test
    @DisplayName("Topic 声明：NewTopic / TopicBuilder 都能用")
    void topicDeclaration() {
        NewTopic t = new NewTopic("order.created", 6, (short) 1);
        assertEquals("order.created", t.name());
        assertNotNull(t.numPartitions());

        NewTopic t2 = TopicBuilder.name("order.dlq").partitions(1).replicas(1).build();
        assertEquals("order.dlq", t2.name());
    }

    @Test
    @DisplayName("退避：ExponentialBackOff 存在，序列从 1s 开始递增")
    void backOff() {
        ExponentialBackOff backOff = new ExponentialBackOff(1000L, 2.0);
        backOff.setMaxElapsedTime(15_000L);

        BackOffExecution exec = backOff.start();
        long first = exec.nextBackOff();
        long second = exec.nextBackOff();
        long third = exec.nextBackOff();

        assertEquals(1000L, first, "首次退避应该是 1s");
        assertTrue(second >= first, "退避应递增");
        assertTrue(third >= second, "退避应递增");
    }

    @Test
    @DisplayName("错误处理器：SeekToCurrentErrorHandler + 不重试异常（2.5.14 是单数）")
    void errorHandler() {
        ExponentialBackOff backOff = new ExponentialBackOff(1000L, 2.0);
        backOff.setMaxElapsedTime(15_000L);

        SeekToCurrentErrorHandler handler = new SeekToCurrentErrorHandler(backOff);
        handler.addNotRetryableException(DuplicateKeyException.class);
        assertNotNull(handler);
    }

    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("完整形态：死信恢复器 + 退避（就是清单第 1 节那段）")
    void errorHandlerWithRecoverer() {
        KafkaOperations<String, String> ops = Mockito.mock(KafkaOperations.class);

        DeadLetterPublishingRecoverer recoverer = new DeadLetterPublishingRecoverer(
                ops, (record, ex) -> new TopicPartition("order.dlq", 0));

        ExponentialBackOff backOff = new ExponentialBackOff(1000L, 2.0);
        backOff.setMaxElapsedTime(15_000L);

        SeekToCurrentErrorHandler handler = new SeekToCurrentErrorHandler(recoverer, backOff);
        handler.addNotRetryableException(DuplicateKeyException.class);
        assertNotNull(handler);
    }

    @Test
    @DisplayName("手动提交：Acknowledgment 在 support 包下")
    void manualAck() {
        Acknowledgment ack = Mockito.mock(Acknowledgment.class);
        assertNotNull(ack);
    }

    @Test
    @DisplayName("生产端：KafkaTemplate.send(topic, key, value) 存在")
    void producerSignature() throws Exception {
        Method send = KafkaTemplate.class.getMethod("send", String.class, Object.class, Object.class);
        assertNotNull(send);
    }

    @Test
    @DisplayName("监听器：@KafkaListener 的 topics / concurrency 可用")
    void listenerAnnotation() throws Exception {
        Method onMessage = SampleListener.class.getDeclaredMethod("onMessage", String.class, Acknowledgment.class);
        KafkaListener ann = onMessage.getAnnotation(KafkaListener.class);
        assertNotNull(ann);
        assertEquals("order.created", ann.topics()[0]);
        assertEquals("3", ann.concurrency());
    }

    @Test
    @DisplayName("纪律：2.5.14 里没有 DefaultErrorHandler，也没有 ExponentialBackOffWithMaxRetries")
    void bannedApisMustNotExist() {
        assertThrows(ClassNotFoundException.class,
                () -> Class.forName("org.springframework.kafka.listener.DefaultErrorHandler"));
        assertThrows(ClassNotFoundException.class,
                () -> Class.forName("org.springframework.util.backoff.ExponentialBackOffWithMaxRetries"));
    }

    /** 只给注解做编译 + 反射校验用。它不是 Bean，Spring 不会处理这个监听器。 */
    static class SampleListener {
        @KafkaListener(topics = "order.created", concurrency = "3")
        public void onMessage(String payload, Acknowledgment ack) {
            // D3 才写实现
        }
    }
}
