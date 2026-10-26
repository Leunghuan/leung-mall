package com.leung.service;

import com.leung.config.OrderPipelineProperties;
import com.leung.dto.mq.OrderCreatedMessage;
import com.leung.utils.RedisConstants;
import lombok.RequiredArgsConstructor;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;

import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;

/** 请求只做预占与事件记录；不直接发送 Kafka、不等待数据库建单。 */
@Service
@RequiredArgsConstructor
public class RedisReservationStore {
    private static final DefaultRedisScript<Long> RESERVE = new DefaultRedisScript<>();
    static {
        RESERVE.setLocation(new ClassPathResource("seckill.lua"));
        RESERVE.setResultType(Long.class);
    }
    private final StringRedisTemplate redis;
    private final OrderPipelineProperties properties;

    public Long reserve(Long voucherId, Long userId, Long orderId, String traceId) {
        return redis.execute(RESERVE, Arrays.asList(RedisConstants.seckillStockKey(voucherId),
                        RedisConstants.seckillOrderKey(voucherId), properties.getStreamKey(), metaKey(orderId)),
                userId.toString(), orderId.toString(), RedisConstants.SECKILL_ORDER_TTL.toString(),
                voucherId.toString(), traceId == null ? "" : traceId);
    }

    public OrderCreatedMessage find(Long orderId) {
        Map<Object, Object> entries = redis.opsForHash().entries(metaKey(orderId));
        if (entries.isEmpty()) return null;
        Map<String, String> fields = new HashMap<>();
        entries.forEach((key, value) -> fields.put(key.toString(), value.toString()));
        return fromFields(fields);
    }

    public static OrderCreatedMessage fromFields(Map<String, String> fields) {
        return OrderCreatedMessage.builder().orderId(Long.valueOf(fields.get("orderId")))
                .userId(Long.valueOf(fields.get("userId"))).voucherId(Long.valueOf(fields.get("voucherId")))
                .reservedAt(Long.valueOf(fields.get("reservedAt")))
                .createTime(Long.valueOf(fields.get("reservedAt"))).traceId(fields.get("traceId")).build();
    }

    public static String metaKey(Long orderId) {
        return "seckill:reservation:" + orderId;
    }
}
