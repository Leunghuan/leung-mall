package com.leung.config;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.Expiry;
import com.github.benmanes.caffeine.cache.stats.CacheStats;
import com.leung.entity.SeckillVoucher;
import com.leung.service.ISeckillVoucherService;
import org.springframework.stereotype.Component;

import javax.annotation.Resource;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;

/**
 * 券信息本地缓存。实测 getById 每次请求打一次 MySQL、查同一张热点券，占 seckillVoucher 70%。
 *
 * <p>只缓存券的定义，不含库存（库存在 Redis 与 DB，不经过这里），所以缓存陈旧不会超卖。
 * <p>caffeine 必须 2.x：3.x 是 Java 11 字节码，JDK8 下会 UnsupportedClassVersionError。
 */
@Component
public class VoucherCache {

    private static final long BASE_TTL_MS = 5_000L;
    /** TTL 抖动范围，避免条目同时过期集体回源 */
    private static final long JITTER_MS = 2_000L;
    private static final int MAX_ENTRIES = 4096;

    @Resource
    private ISeckillVoucherService seckillVoucherService;

    private final Cache<Long, SeckillVoucher> cache = Caffeine.newBuilder()
            .maximumSize(MAX_ENTRIES)
            // 用 Expiry 而不是 expireAfterWrite：固定 TTL 会让同批写入的条目同时过期
            .expireAfter(new Expiry<Long, SeckillVoucher>() {
                @Override
                public long expireAfterCreate(Long key, SeckillVoucher value, long currentTime) {
                    long ttlMs = BASE_TTL_MS + ThreadLocalRandom.current().nextLong(JITTER_MS);
                    return TimeUnit.MILLISECONDS.toNanos(ttlMs);
                }

                @Override
                public long expireAfterUpdate(Long key, SeckillVoucher value, long currentTime,
                                              long currentDuration) {
                    return currentDuration;
                }

                @Override
                public long expireAfterRead(Long key, SeckillVoucher value, long currentTime,
                                            long currentDuration) {
                    return currentDuration;
                }
            })
            .recordStats()
            .build();

    /** 未命中/已过期才回源。get(key, mapping) 对同一 key 只让一个线程回源，无需自己加锁 */
    public SeckillVoucher get(Long voucherId) {
        if (voucherId == null) {
            return null;
        }
        return cache.get(voucherId, id -> seckillVoucherService.getById(id));
    }

    public String stats() {
        CacheStats s = cache.stats();
        return String.format("券缓存 请求=%d 命中率=%.2f%% 平均加载=%.2fms 逐出=%d 条目=%d",
                s.requestCount(), s.hitRate() * 100,
                s.averageLoadPenalty() / 1_000_000.0,
                s.evictionCount(), cache.estimatedSize());
    }
}
