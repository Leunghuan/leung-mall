package com.hmdp.service.impl;

import cn.hutool.core.util.BooleanUtil;
import cn.hutool.core.util.StrUtil;
import cn.hutool.json.JSONUtil;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.hmdp.dto.Result;
import com.hmdp.entity.Shop;
import com.hmdp.mapper.ShopMapper;
import com.hmdp.service.IShopService;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.hmdp.utils.RedisConstants;
import com.hmdp.utils.SystemConstants;
import org.springframework.data.geo.Distance;
import org.springframework.data.geo.GeoResult;
import org.springframework.data.geo.GeoResults;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.connection.RedisGeoCommands;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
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
 * @author 虎哥
 * @since 2021-12-22
 */
@Service
public class ShopServiceImpl extends ServiceImpl<ShopMapper, Shop> implements IShopService {
    @Resource
    private StringRedisTemplate stringRedisTemplate;

    private static final Random random = new Random();

    /** 释放锁的 Lua 脚本：比较持有者与删除必须是原子的一步 */
    private static final DefaultRedisScript<Long> UNLOCK_SCRIPT;
    static {
        UNLOCK_SCRIPT = new DefaultRedisScript<>();
        UNLOCK_SCRIPT.setLocation(new ClassPathResource("unlock.lua"));
        UNLOCK_SCRIPT.setResultType(Long.class);
    }
    @Override
    public Result queryById(Long id) {
        //1.查询redis中是否已经缓存（先读缓存，命中直接返回，避免打到数据库）
        String shopJson = stringRedisTemplate.opsForValue().get(RedisConstants.CACHE_SHOP_KEY + id);
        if (StrUtil.isNotBlank(shopJson)){return Result.ok(JSONUtil.toBean(shopJson,Shop.class));}
        //2.命中空字符串：说明之前查过、数据库里确实没有，直接返回，防止缓存穿透
        if (shopJson != null){return Result.fail("店铺信息不存在");}
        //3.缓存未命中，需要重建：用"每店铺一把互斥锁"保证只有一个线程去查数据库，防止缓存击穿
        String lockKey = RedisConstants.LOCK_SHOP_KEY + id;
        String lockValue = null;
        Shop shop = null;
        try {
            lockValue = tryLock(lockKey);
            if (lockValue == null){
                //没抢到锁：说明别人正在重建缓存，短暂等待后重试一次（用循环，不用递归，避免栈增长）
                Thread.sleep(50);
                return queryById(id);
            }
            //4.拿到锁的线程去查数据库（双重检查：可能别人刚重建完）
            shopJson = stringRedisTemplate.opsForValue().get(RedisConstants.CACHE_SHOP_KEY + id);
            if (StrUtil.isNotBlank(shopJson)){
                return Result.ok(JSONUtil.toBean(shopJson, Shop.class));
            }
            shop = getById(id);
            //5.数据库里也不存在：把空值写进缓存（TTL 短一些），下次同样的请求就直接被挡在缓存层
            if (shop == null){
                stringRedisTemplate.opsForValue().set(RedisConstants.CACHE_SHOP_KEY + id,"",RedisConstants.CACHE_NULL_TTL, TimeUnit.MINUTES);
                return Result.fail("店铺不存在");
            }
            //6.数据库里存在：写入缓存，TTL 加随机值，避免大批 key 同时过期造成缓存雪崩
            int randomTime = random.nextInt(5);
            stringRedisTemplate.opsForValue().set(RedisConstants.CACHE_SHOP_KEY + id,JSONUtil.toJsonStr(shop),RedisConstants.CACHE_SHOP_TTL+randomTime, TimeUnit.MINUTES);
        } catch (InterruptedException e) {
            //恢复中断标记，避免吞掉中断信号
            Thread.currentThread().interrupt();
            throw new RuntimeException(e);
        } finally {
            //只释放自己加的锁
            unlock(lockKey, lockValue);
        }
        return Result.ok(shop);
    }

    /**
     * 尝试获取互斥锁，返回锁的持有者标识；返回 null 表示没抢到
     */
    private String tryLock(String key){
        String value = UUID.randomUUID().toString();
        Boolean flag = stringRedisTemplate.opsForValue().setIfAbsent(key, value, RedisConstants.LOCK_SHOP_TTL, TimeUnit.SECONDS);
        return BooleanUtil.isTrue(flag) ? value : null;
    }

    /**
     * 释放锁：用 Lua 脚本把"比较持有者"和"删除"合成一个原子操作
     * 否则 GET 之后、DEL 之前的空档里，锁可能已经过期并被别的线程重新持有，DEL 就会误删别人的锁
     */
    private void unlock(String key, String value){
        if (value == null){
            return;
        }
        stringRedisTemplate.execute(UNLOCK_SCRIPT, Collections.singletonList(key), value);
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
