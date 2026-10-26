package com.leung.config;

import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import javax.annotation.PostConstruct;
import javax.annotation.Resource;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 启动时报出 Redis 的持久化设置，并对"AOF 被关掉"报警。
 *
 * <p>阶段二新增的 Stream 和尚未登记数据库的预占仍依赖 Redis 持久化。
 * 已登记的 PENDING 可以由数据库继续对账；尚未登记的事件若连同 Redis 数据丢失则无法凭空恢复。
 * AOF 状态用日志和指标暴露，但 AOF 开启也不代表任何故障下绝对不丢。
 */
@Slf4j
@Component
public class RedisPersistenceChecker {

    @Resource
    private StringRedisTemplate stringRedisTemplate;
    @Resource
    private MeterRegistry meterRegistry;

    /** 1 = AOF 开着，0 = 关着，-1 = 还没查到。给 Prometheus 看的 */
    private final AtomicInteger aofEnabled = new AtomicInteger(-1);

    /** gauge 持的是弱引用，必须有字段一直持有它，否则被 GC 掉、指标变 NaN */
    @PostConstruct
    public void registerGauge() {
        meterRegistry.gauge("redis_aof_enabled", aofEnabled);
    }

    @EventListener(ApplicationReadyEvent.class)
    public void report() {
        try {
            // RedisConnection 本身带着 RedisServerCommands，直接调就行，不用 serverCommands()
            Properties cfg = stringRedisTemplate.execute(
                    (RedisCallback<Properties>) conn -> conn.getConfig("append*"));
            Properties info = stringRedisTemplate.execute(
                    (RedisCallback<Properties>) conn -> conn.info("persistence"));

            String appendonly = cfg == null ? null : cfg.getProperty("appendonly");
            String appendfsync = cfg == null ? null : cfg.getProperty("appendfsync");
            String size = info == null ? null : info.getProperty("aof_current_size");
            String writeStatus = info == null ? null : info.getProperty("aof_last_write_status");

            boolean on = "yes".equalsIgnoreCase(appendonly);
            aofEnabled.set(on ? 1 : 0);

            long kb = 0L;
            try {
                kb = Long.parseLong(size) / 1024L;
            } catch (Exception ignore) {
                // size 拿不到就显示 0，不值得为它中断
            }

            if (on) {
                log.info("Redis 持久化：appendonly={} appendfsync={} AOF={}KB 写入状态={}",
                        appendonly, appendfsync, kb, writeStatus);
            } else {
                log.error("Redis 的 AOF 没开（appendonly={}），预占/Stream 的恢复只能依赖其他持久化机制（如 RDB），"
                        + "可能丢失最近事件。检查持久化目录挂载、appendonly 与 appendfsync 配置", appendonly);
            }
        } catch (Exception e) {
            // 查不到不该影响启动，但要说一声
            log.warn("查 Redis 持久化设置失败：{}", e.toString());
        }
    }
}
