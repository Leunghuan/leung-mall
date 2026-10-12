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
 * <p>对账判断"这笔预占没落库"的唯一依据是 Redis 台账，而它只活在内存 + AOF 里，
 * 数据库里没有副本。重建容器时少带一个 --appendonly 参数，AOF 就会静默关掉，
 * 所以把状态打成一行日志 + redis_aof_enabled 指标，让它在启动那一刻可见。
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
                log.error("Redis 的 AOF 没开（appendonly={}）！台账只在内存里，"
                        + "Redis 一重启就无法判断哪些预占没落库，对账 Job 的补发依据会失效。"
                        + "查容器启动参数里有没有 --appendonly yes", appendonly);
            }
        } catch (Exception e) {
            // 查不到不该影响启动，但要说一声
            log.warn("查 Redis 持久化设置失败：{}", e.toString());
        }
    }
}
