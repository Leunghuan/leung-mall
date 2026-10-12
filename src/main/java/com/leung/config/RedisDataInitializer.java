package com.leung.config;

import com.leung.entity.Shop;
import com.leung.service.IShopService;
import com.leung.utils.RedisConstants;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.data.geo.Point;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import javax.annotation.Resource;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

/**
 * 启动时把 MySQL 里商铺的经纬度导入 Redis 的 GEO 结构。
 *
 * <p>为什么需要它：Redis 的 GEO 是独立的一份数据，不会自动跟随 MySQL 变化。
 * 不导入，"附近商铺"（/shop/of/type?x=..&y=..）永远查到空列表。</p>
 *
 * <p>为什么做成"幂等 + 自带 TTL"：每次启动都重刷一遍，开发期改了店铺坐标也能生效；
 * 同时给 key 设过期时间，即使哪天漏了更新，数据也不会永久陈旧。</p>
 */
@Slf4j
@Component
public class RedisDataInitializer implements ApplicationRunner {

    @Resource
    private IShopService shopService;
    @Resource
    private StringRedisTemplate stringRedisTemplate;

    @Override
    public void run(ApplicationArguments args) {
        //导入失败不应该让整个应用起不来：这里只做数据准备，属于"尽力而为"
        try {
            doImport();
        } catch (Exception e) {
            log.warn("GEO 商铺坐标导入失败，附近商铺功能将返回空结果", e);
        }
    }

    private void doImport() {
        List<Shop> shops = shopService.list();
        if (shops == null || shops.isEmpty()) {
            log.warn("商铺数据为空，跳过 GEO 导入");
            return;
        }
        //按商铺类型分组：查询时是按 typeId 分开查的，所以 GEO 的 key 也按 typeId 分开建
        Map<Long, List<Shop>> map = shops.stream()
                .filter(shop -> shop.getTypeId() != null && shop.getX() != null && shop.getY() != null)
                .collect(Collectors.groupingBy(Shop::getTypeId));

        map.forEach((typeId, list) -> {
            String key = RedisConstants.SHOP_GEO_KEY + typeId;
            list.forEach(shop -> stringRedisTemplate.opsForGeo().add(
                    key, new Point(shop.getX(), shop.getY()), shop.getId().toString()));
            //给 GEO key 一个较长的过期时间，避免数据永久失真
            stringRedisTemplate.expire(key, RedisConstants.SHOP_GEO_TTL, TimeUnit.MINUTES);
        });
        log.info("GEO 商铺坐标导入完成，共 {} 个类型、{} 家商铺", map.size(), shops.size());
    }
}
