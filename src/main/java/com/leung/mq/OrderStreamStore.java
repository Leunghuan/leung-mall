package com.leung.mq;

import com.leung.config.OrderPipelineProperties;
import lombok.RequiredArgsConstructor;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.connection.stream.*;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.*;

/** 转投队列的标准 Redis 命令；兼容当前实际使用的 Redisson 与测试中的 Lettuce 连接工厂。 */
@Component
@RequiredArgsConstructor
public class OrderStreamStore {
    private static final DefaultRedisScript<Long> ACK = new DefaultRedisScript<>();
    private static final DefaultRedisScript<List> CLAIM = new DefaultRedisScript<>();
    static {
        ACK.setLocation(new ClassPathResource("ack_order_stream.lua"));
        ACK.setResultType(Long.class);
        CLAIM.setLocation(new ClassPathResource("claim_order_stream.lua"));
        CLAIM.setResultType(List.class);
    }
    private final StringRedisTemplate redis;
    private final OrderPipelineProperties properties;

    public void ensureGroup() {
        try {
            // 必须从 0 开始，而不是 $：首次启动时 Stream 可能已经有待转投事件。
            redis.execute((RedisCallback<String>) connection -> connection.streamCommands().xGroupCreate(
                    bytes(properties.getStreamKey()), properties.getStreamGroup(), ReadOffset.from("0-0"), true));
        } catch (Exception e) {
            if (!contains(e, "BUSYGROUP")) throw e;
        }
        // ACK 时会删除正文，所以拒绝与其他消费组共用该 Stream，防止破坏其消息。
        StreamInfo.XInfoGroups groups = redis.opsForStream().groups(properties.getStreamKey());
        if (groups != null && groups.size() != 1) {
            throw new IllegalStateException("订单转投 Stream 只能有一个消费组，请使用独立 Stream key");
        }
    }

    public PendingMessages pending(String after, int count) {
        return redis.opsForStream().pending(properties.getStreamKey(), properties.getStreamGroup(),
                Range.rightUnbounded(Range.Bound.exclusive(after)), count);
    }

    public long pendingCount() {
        PendingMessagesSummary summary = redis.opsForStream().pending(properties.getStreamKey(), properties.getStreamGroup());
        return summary == null ? 0 : summary.getTotalPendingMessages();
    }

    public List<MapRecord<String, String, String>> claim(String consumer, RecordId id, long minIdleMs) {
        // Redisson 3.17.7 的 Spring Data 适配器错误地读取可空 idleTime 作为必需 minIdleTime，
        // 直接调用 xClaim 会 NPE。使用标准命令脚本，保持两种驱动的服务端最小空闲检查一致。
        List<?> claimed = redis.execute(CLAIM, Collections.singletonList(properties.getStreamKey()),
                properties.getStreamGroup(), consumer, String.valueOf(minIdleMs), id.getValue());
        List<MapRecord<String, String, String>> records = new ArrayList<>();
        if (claimed != null) for (Object item : claimed) {
            List<?> entry = (List<?>) item;
            List<?> values = (List<?>) entry.get(1);
            Map<String, String> fields = new HashMap<>();
            for (int i = 0; i < values.size(); i += 2) fields.put(text(values.get(i)), text(values.get(i + 1)));
            records.add(MapRecord.create(properties.getStreamKey(), fields).withId(RecordId.of(text(entry.get(0)))));
        }
        return records;
    }

    @SuppressWarnings("unchecked")
    public List<MapRecord<String, String, String>> read(String consumer, int count) {
        return redis.<String, String>opsForStream().read(Consumer.from(properties.getStreamGroup(), consumer),
                StreamReadOptions.empty().count(count),
                StreamOffset.create(properties.getStreamKey(), ReadOffset.lastConsumed()));
    }

    public void acknowledge(RecordId id) {
        Long result = redis.execute(ACK, Collections.singletonList(properties.getStreamKey()),
                properties.getStreamGroup(), id.getValue());
        if (result == null) throw new IllegalStateException("Stream 确认未返回结果");
    }

    public static boolean contains(Throwable failure, String marker) {
        for (Throwable current = failure; current != null; current = current.getCause()) {
            if (current.getMessage() != null && current.getMessage().contains(marker)) return true;
        }
        return false;
    }

    private static byte[] bytes(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }

    private static String text(Object value) {
        return value instanceof byte[] ? new String((byte[]) value, StandardCharsets.UTF_8) : value.toString();
    }
}
