package com.leung.utils;

public class RedisConstants {
    public static final String LOGIN_CODE_KEY = "login:code:";
    public static final Long LOGIN_CODE_TTL = 2L;

    public static final Long CACHE_NULL_TTL = 2L;

    public static final Long CACHE_SHOP_TTL = 30L;
    public static final Long CACHE_SHOP_TYPE_TTL = 30L;
    /** 逻辑过期：店铺类型缓存多久算“该刷新了”（分钟） */
    public static final Long CACHE_SHOP_TYPE_LOGICAL_TTL = 30L;
    /** 逻辑过期的物理 TTL（小时）：只做兜底清理，必须远大于逻辑过期，否则 key 消失就退回并发回源 */
    public static final Long CACHE_SHOP_TYPE_PHYSICAL_TTL = 24L;
    /** 逻辑过期重建锁。注意 RedisLock 会再拼一层 "lock:"，所以这里不写 lock: 前缀 */
    public static final String LOCK_SHOP_TYPE_BUILD_KEY = "shop:type:build";
    public static final String CACHE_SHOP_KEY = "cache:shop:";
    public static final String CACHE_SHOP_TYPE_KEY = "cache:shop:type:";
    public static final String LOCK_SHOP_KEY = "lock:shop:";
    public static final Long LOCK_SHOP_TTL = 10L;

    public static final String SECKILL_STOCK_KEY = "seckill:stock:";
    public static final Long SECKILL_STOCK_TTL = 60L;
    /** 秒杀预占台账：Hash，userId -> orderId。对账 Job 靠它比对 DB */
    public static final String SECKILL_ORDER_KEY = "seckill:order:";
    /** 已建订单库存归还标记：不设短TTL，防止迟到重试再次加库存，不能随意删除。 */
    public static final String SECKILL_RELEASE_MARKER_KEY = "seckill:released:";
    /** 台账 TTL（秒）。要长于对账周期，也要覆盖整个活动时长 */
    public static final Long SECKILL_ORDER_TTL = 24 * 60 * 60L;

    /** 同一用户的下单串行锁，拼 userId */
    public static final String LOCK_ORDER_KEY = "lock:order:";
    /** 超时扫单的分布式锁：多实例下只让一个实例扫 */
    public static final String LOCK_ORDER_TIMEOUT_KEY = "lock:order-timeout";
    /** 对账 Job 的分布式锁 */
    public static final String LOCK_RECONCILE_KEY = "lock:reconcile";

    public static final String BLOG_LIKED_KEY = "blog:liked:";
    public static final String FEED_KEY = "feed:";
    public static final String SHOP_GEO_KEY = "shop:geo:";
    public static final Long SHOP_GEO_TTL = 120L;
    public static final String USER_SIGN_KEY = "sign:";
    public static final String FOLLOWS = "follows:";
    public static final String LOGIN_CODE_LIMIT_KEY = "login:code:limit:";
    public static final Long LOGIN_CODE_LIMIT_TTL = 60L;
    public static final int FEED_MAX_SIZE = 1000;

    /** seckill:stock:{voucherId} */
    public static String seckillStockKey(Long voucherId) {
        return SECKILL_STOCK_KEY + voucherId;
    }

    /** seckill:order:{voucherId} */
    public static String seckillOrderKey(Long voucherId) {
        return SECKILL_ORDER_KEY + voucherId;
    }

    public static String stockReleaseMarkerKey(Long orderId) {
        return SECKILL_RELEASE_MARKER_KEY + orderId;
    }
}
