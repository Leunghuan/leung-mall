package com.leung.service.impl;

import cn.hutool.json.JSONUtil;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.leung.dto.Result;
import com.leung.entity.ShopType;
import com.leung.mapper.ShopTypeMapper;
import com.leung.service.IShopTypeService;
import com.leung.utils.ILock;
import com.leung.utils.RedisConstants;
import com.leung.utils.RedisData;
import com.leung.utils.RedisLock;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.stereotype.Service;

import javax.annotation.Resource;
import java.time.LocalDateTime;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 店铺类型：逻辑过期缓存。
 *
 * <p>key 不设短 TTL，过期时间存在 value 里（RedisData）。过期后<b>返回旧值</b>并异步重建，
 * 请求永不阻塞。与 ShopServiceImpl 的互斥锁方案是两种取舍：那边一致性优先，这边可用性优先。
 *
 * <p>代价：最坏返回 30 分钟前的数据。分类几乎不变，可接受。
 */
@Slf4j
@Service
public class ShopTypeServiceImpl extends ServiceImpl<ShopTypeMapper, ShopType> implements IShopTypeService {

    @Resource
    private StringRedisTemplate stringRedisTemplate;
    @Resource(name = "cacheRebuildExecutor")
    private ThreadPoolTaskExecutor rebuildExecutor;

    /** 本机重建去重；跨实例去重靠 Redis 锁 */
    private final AtomicBoolean rebuilding = new AtomicBoolean(false);

    @Override
    public Result get() {
        String json = stringRedisTemplate.opsForValue().get(RedisConstants.CACHE_SHOP_TYPE_KEY);

        // 冷启动：没有旧值可返回，只能同步建
        if (json == null) {
            return Result.ok(loadAndCache());
        }

        RedisData redisData = JSONUtil.toBean(json, RedisData.class);
        List<ShopType> cached = toList(redisData.getData());

        // 未过期：直接返回
        if (redisData.getExpireTime() != null
                && redisData.getExpireTime().isAfter(LocalDateTime.now())) {
            return Result.ok(cached);
        }

        // 已过期：先拿旧值，再尝试后台重建
        if (rebuilding.compareAndSet(false, true)) {
            try {
                rebuildExecutor.execute(this::rebuildAsync);
            } catch (Exception e) {
                rebuilding.set(false);
                log.warn("重建任务被拒绝，继续返回旧值", e);
            }
        }
        return Result.ok(cached);
    }

    /** 异步重建：本机已去重，这里再抢 Redis 锁做跨实例去重 */
    private void rebuildAsync() {
        try {
            ILock lock = new RedisLock(RedisConstants.LOCK_SHOP_TYPE_BUILD_KEY, stringRedisTemplate);
            if (!lock.tryLock(RedisConstants.LOCK_SHOP_TTL)) {
                return;
            }
            try {
                // 双重检查：加锁期间可能已被别的实例重建
                String json = stringRedisTemplate.opsForValue().get(RedisConstants.CACHE_SHOP_TYPE_KEY);
                if (json != null) {
                    RedisData rd = JSONUtil.toBean(json, RedisData.class);
                    if (rd.getExpireTime() != null && rd.getExpireTime().isAfter(LocalDateTime.now())) {
                        return;
                    }
                }
                List<ShopType> list = query().orderByAsc("sort").list();
                if (list == null || list.isEmpty()) {
                    // 不清缓存：旧值还能用
                    log.warn("异步重建拿到空列表，保留旧值");
                    return;
                }
                writeCache(list);
                log.info("店铺类型缓存已异步重建，共 {} 条", list.size());
            } finally {
                lock.unlock();
            }
        } catch (Exception e) {
            log.error("店铺类型缓存异步重建失败，继续使用旧值", e);
        } finally {
            rebuilding.set(false);
        }
    }

    /** 冷启动建缓存；抢不到锁或异常就直接查库兜底 */
    private List<ShopType> loadAndCache() {
        ILock lock = new RedisLock(RedisConstants.LOCK_SHOP_TYPE_BUILD_KEY, stringRedisTemplate);
        try {
            if (lock.tryLock(RedisConstants.LOCK_SHOP_TTL)) {
                try {
                    String json = stringRedisTemplate.opsForValue().get(RedisConstants.CACHE_SHOP_TYPE_KEY);
                    if (json != null) {
                        return toList(JSONUtil.toBean(json, RedisData.class).getData());
                    }
                    List<ShopType> list = query().orderByAsc("sort").list();
                    if (list != null && !list.isEmpty()) {
                        writeCache(list);
                    }
                    return list == null ? Collections.emptyList() : list;
                } finally {
                    lock.unlock();
                }
            }
        } catch (Exception e) {
            log.error("冷启动建缓存失败，直接查库", e);
        }
        return query().orderByAsc("sort").list();
    }

    private void writeCache(List<ShopType> list) {
        RedisData redisData = new RedisData();
        redisData.setData(list);
        redisData.setExpireTime(LocalDateTime.now().plusMinutes(RedisConstants.CACHE_SHOP_TYPE_LOGICAL_TTL));
        stringRedisTemplate.opsForValue().set(RedisConstants.CACHE_SHOP_TYPE_KEY,
                JSONUtil.toJsonStr(redisData),
                RedisConstants.CACHE_SHOP_TYPE_PHYSICAL_TTL, TimeUnit.HOURS);
    }

    /** RedisData.data 是 Object，Hutool 转回来是 JSONArray，必须再走一次 JSON 才能还原成 List<ShopType> */
    private List<ShopType> toList(Object data) {
        if (data == null) {
            return Collections.emptyList();
        }
        return JSONUtil.toList(JSONUtil.toJsonStr(data), ShopType.class);
    }
}
