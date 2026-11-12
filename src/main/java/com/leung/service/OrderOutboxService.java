package com.leung.service;

import com.leung.config.OrderOutboxProperties;
import com.leung.entity.OrderOutbox;
import com.leung.mapper.OrderOutboxMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.UUID;

/** 仅操作数据库；短事务领取完成后才能去发网络请求，结果回写再次单独提交。 */
@Service
@RequiredArgsConstructor
public class OrderOutboxService {
    private final OrderOutboxMapper mapper;
    private final OrderOutboxProperties properties;

    /** 原MQ投递入口仍默认只处理到期检查，不能因增加新类型就混发库存归还任务。 */
    public List<Long> candidates() { return candidates(OrderOutbox.ORDER_TIMEOUT_CHECK); }

    public List<Long> candidates(String eventType) {
        checkType(eventType);
        return mapper.candidates(eventType, properties.getBatchSize());
    }

    @Transactional(rollbackFor = Exception.class)
    public OrderOutbox claim(Long id) {
        return claim(id, OrderOutbox.ORDER_TIMEOUT_CHECK);
    }

    /** 两个公开入口都保留事务注解：默认入口内部调用时，使用外层已经开启的同一事务。 */
    @Transactional(rollbackFor = Exception.class)
    public OrderOutbox claim(Long id, String eventType) {
        checkType(eventType);
        if (mapper.failExhausted(id, eventType, properties.getMaxAttempts()) == 1) return null;
        // 每次领取生成新凭证。即使同一个实例重新领取，也不能继续使用上次的owner。
        String owner = UUID.randomUUID().toString();
        if (mapper.claim(id, eventType, owner, properties.getLeaseSeconds(), properties.getMaxAttempts()) == 0) return null;
        return mapper.selectById(id);
    }

    public boolean succeed(OrderOutbox event) {
        return mapper.succeed(event.getId(), event.getLeaseOwner()) == 1;
    }

    public boolean failed(OrderOutbox event, Exception error) {
        // 只记录异常类型，避免网络异常正文带入凭据；完整调用栈由应用日志定位。
        String summary = error.getClass().getSimpleName();
        if (error instanceof IllegalArgumentException) {
            return mapper.reject(event.getId(), event.getLeaseOwner(), "事件校验失败：" + summary) == 1;
        }
        long multiplier = 1L << Math.min(20, Math.max(0, event.getAttempts() - 1));
        int delay = (int) Math.min(properties.getRetryMaxSeconds(), properties.getRetryInitialSeconds() * multiplier);
        return mapper.retry(event.getId(), event.getLeaseOwner(), delay, properties.getMaxAttempts(), summary) == 1;
    }

    private void checkType(String eventType) {
        if (!OrderOutbox.ORDER_TIMEOUT_CHECK.equals(eventType) && !OrderOutbox.REDIS_STOCK_RELEASE.equals(eventType)) {
            throw new IllegalArgumentException("不支持的Outbox事件类型");
        }
    }
}
