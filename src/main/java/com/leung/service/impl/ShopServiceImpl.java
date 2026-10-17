package com.leung.service.impl;

import cn.hutool.core.util.StrUtil;
import cn.hutool.json.JSONUtil;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.leung.dto.Result;
import com.leung.entity.Shop;
import com.leung.mapper.ShopMapper;
import com.leung.service.IShopService;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.leung.utils.ILock;
import com.leung.utils.RedisConstants;
import com.leung.utils.RedisLock;
import com.leung.utils.SystemConstants;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.geo.Distance;
import org.springframework.data.geo.GeoResult;
import org.springframework.data.geo.GeoResults;
import org.springframework.data.redis.connection.RedisGeoCommands;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.domain.geo.GeoReference;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import javax.annotation.Resource;
import java.util.*;
import java.util.concurrent.TimeUnit;

/**
 * <p>
 *  服务实现类
 * </p>
 *
 */
@Slf4j
@Service
public class ShopServiceImpl extends ServiceImpl<ShopMapper, Shop> implements IShopService {
    @Resource
    private StringRedisTemplate stringRedisTemplate;

    private static final Random random = new Random();
    /** 抢锁最多尝试次数 */
    private static final int MAX_SPIN = 5;
    /** 退避基数与单次上限（ms） */
    private static final long SPIN_BASE_MS = 20L;
    private static final long SPIN_MAX_MS = 200L;

    @Override
    public Result queryById(Long id) {
        final String cacheKey = RedisConstants.CACHE_SHOP_KEY + id;
        //1.读缓存，命中直接返回
        String shopJson = stringRedisTemplate.opsForValue().get(cacheKey);
        if (StrUtil.isNotBlank(shopJson)){return Result.ok(JSONUtil.toBean(shopJson,Shop.class));}
        //2.空值缓存：数据库里确实没有，防穿透
        if (shopJson != null){return Result.fail("店铺信息不存在");}

        //3.自旋抢锁重建（有界，不递归）
        ILock lock = new RedisLock(RedisConstants.LOCK_SHOP_KEY + id, stringRedisTemplate);
        boolean locked = false;
        try {
            for (int i = 0; i < MAX_SPIN; i++) {
                if (lock.tryLock(RedisConstants.LOCK_SHOP_TTL)) {
                    locked = true;
                    break;
                }
                //抢不到说明别人正在重建：退避后再试，期间对方可能已经写好
                if (!backoff(i)) {
                    throw new IllegalStateException("等待重建缓存时被中断");
                }
                String again = stringRedisTemplate.opsForValue().get(cacheKey);
                if (StrUtil.isNotBlank(again)) {
                    return Result.ok(JSONUtil.toBean(again, Shop.class));
                }
                if (again != null) {
                    return Result.fail("店铺信息不存在");
                }
            }

            if (!locked) {
                //4.自旋耗尽：可用性优先，直查数据库（不写缓存，避免并发回填）
                log.warn("重建缓存抢锁失败，降级直查数据库：shopId={}", id);
                Shop shop = getById(id);
                return shop == null ? Result.fail("店铺不存在") : Result.ok(shop);
            }

            //5.持锁：双重检查 -> 查库 -> 回填
            shopJson = stringRedisTemplate.opsForValue().get(cacheKey);
            if (StrUtil.isNotBlank(shopJson)){
                return Result.ok(JSONUtil.toBean(shopJson, Shop.class));
            }
            if (shopJson != null){
                return Result.fail("店铺信息不存在");
            }
            Shop shop = getById(id);
            //数据库里也不存在：写空值（TTL 短），下次请求挡在缓存层
            if (shop == null){
                stringRedisTemplate.opsForValue().set(cacheKey,"",RedisConstants.CACHE_NULL_TTL, TimeUnit.MINUTES);
                return Result.fail("店铺不存在");
            }
            //TTL 加随机值，避免大批 key 同时过期造成雪崩
            int randomTime = random.nextInt(5);
            stringRedisTemplate.opsForValue().set(cacheKey, JSONUtil.toJsonStr(shop),
                    RedisConstants.CACHE_SHOP_TTL + randomTime, TimeUnit.MINUTES);
            return Result.ok(shop);
        } finally {
            //只释放自己真正拿到的锁
            if (locked) {
                lock.unlock();
            }
        }
    }

    /** 指数退避 20/40/80/160/200ms；被中断返回 false */
    private boolean backoff(int attempt) {
        long ms = Math.min(SPIN_BASE_MS << Math.min(attempt, 4), SPIN_MAX_MS);
        try {
            Thread.sleep(ms);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    @Override
    @Transactional
    public Result update(Shop shop) {
         Long id = shop.getId();
         if (id == null){
             return Result.fail("店铺ID不能为空");
         }
        //1.更新数据库
        updateById(shop);
        //2.删除缓存：必须等事务提交之后再删
        //   如果在事务里就删，并发下别的线程可能读到"未提交的旧值"并把它写回缓存，缓存就一直是脏的
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    stringRedisTemplate.delete(RedisConstants.CACHE_SHOP_KEY + id);
                }
            });
        } else {
            //没有事务时（理论上不会走到）直接删，保证缓存最终一致
            stringRedisTemplate.delete(RedisConstants.CACHE_SHOP_KEY + id);
        }
        return Result.ok();
    }

    @Override
    public Result queryShopByType(Integer typeId, Integer current, Double x, Double y) {
        //是否根据坐标查询
        if (x == null || y == null){
            // 不需要坐标查询 按数据库查询 根据类型分页查询
            Page<Shop> page = query()
                    .eq("type_id", typeId)
                    .page(new Page<>(current, SystemConstants.DEFAULT_PAGE_SIZE));
            // 返回数据
            return Result.ok(page.getRecords());
        }
        //计算分页参数
        int from = (current-1)*SystemConstants.DEFAULT_PAGE_SIZE;
        int end = current*SystemConstants.DEFAULT_PAGE_SIZE;
        //查询redis 按距离排序 分页 结果
        String key = RedisConstants.SHOP_GEO_KEY+typeId;
        GeoResults<RedisGeoCommands.GeoLocation<String>> results = stringRedisTemplate.opsForGeo()
                .search(key, GeoReference.fromCoordinate(x, y),
                        new Distance(5000),
                        RedisGeoCommands.GeoSearchCommandArgs.newGeoSearchArgs().includeDistance().limit(end));
        //解析id
        if (results == null){
            return Result.ok(Collections.emptyList());
        }
        List<GeoResult<RedisGeoCommands.GeoLocation<String>>> content = results.getContent();
        if (content.size() <= from){
            //没有下一页了就结束
            return Result.ok(Collections.emptyList());
        }
        //截取from到end的部分
        List<Long> shopIds = new ArrayList<>(content.size());
        Map<String,Distance> distanceMap = new HashMap<>(content.size());
        content.stream().skip(from).forEach(result->{
            String shopIdStr = result.getContent().getName();
            shopIds.add(Long.valueOf(shopIdStr));
            Distance distance = result.getDistance();
            distanceMap.put(shopIdStr,distance);
        });
        //根据id查询shop
        String idStr = StrUtil.join(",", shopIds);
        List<Shop> shops = query().in("id", shopIds).last("order by field(id," + idStr + ")").list();
        for (Shop shop : shops) {
            shop.setDistance(distanceMap.get(shop.getId().toString()).getValue());
        }
        //返回
        return Result.ok(shops);
    }
}
