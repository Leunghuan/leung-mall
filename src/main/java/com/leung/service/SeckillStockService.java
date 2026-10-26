package com.leung.service;

import com.leung.entity.SeckillVoucher;
import com.leung.utils.RedisConstants;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;

import javax.annotation.Resource;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * 秒杀库存 key 的维护：预热、取消回滚、对账回滚。
 *
 * <p>这个 key 以前没人负责初始化，TTL 还写死 60 分钟：跑满一小时 key 一过期，
 * Lua 那句"key 不存在就返回库存不足"会让所有请求被拒。预热就是补这个。
 * 两个回滚脚本的区别只在"要不要清台账"，理由见两个 .lua 文件。
 */
@Slf4j
@Service
public class SeckillStockService {

    /** 取消订单用：还库存，留台账 */
    private static final DefaultRedisScript<Long> ROLLBACK_SCRIPT;
    /** 对账用：还库存，清台账 */
    private static final DefaultRedisScript<Long> RECONCILE_ROLLBACK_SCRIPT;

    static {
        ROLLBACK_SCRIPT = new DefaultRedisScript<>();
        ROLLBACK_SCRIPT.setLocation(new ClassPathResource("rollback_stock.lua"));
        ROLLBACK_SCRIPT.setResultType(Long.class);

        RECONCILE_ROLLBACK_SCRIPT = new DefaultRedisScript<>();
        RECONCILE_ROLLBACK_SCRIPT.setLocation(new ClassPathResource("reconcile_rollback.lua"));
        RECONCILE_ROLLBACK_SCRIPT.setResultType(Long.class);
    }

    @Resource
    private StringRedisTemplate stringRedisTemplate;
    @Resource
    private ISeckillVoucherService seckillVoucherService;

    /**
     * 取消订单时回滚一次预占：还库存，保留台账（uk_user_voucher 是永久约束，取消不等于能重买）。
     *
     * @return true 表示真的还了；false 表示库存 key 已过期，什么都没做
     */
    public boolean rollbackReservation(Long voucherId) {
        Long r = stringRedisTemplate.execute(ROLLBACK_SCRIPT,
                Collections.singletonList(RedisConstants.seckillStockKey(voucherId)));
        return r != null && r == 1L;
    }

    /**
     * 仅在 MySQL 已提交 REJECTED 后调用。按订单号比较台账，再归还库存和清台账。
     *
     * @return 1 已归还；0 已释放或当前台账不属于此订单；2 库存 key 已过期，仅清台账
     */
    public long reconcileRollback(Long voucherId, Long userId, Long orderId) {
        Long r = stringRedisTemplate.execute(RECONCILE_ROLLBACK_SCRIPT,
                Arrays.asList(RedisConstants.seckillStockKey(voucherId),
                        RedisConstants.seckillOrderKey(voucherId)),
                String.valueOf(userId), String.valueOf(orderId));
        if (r == null) {
            throw new IllegalStateException("Redis 未返回预占释放结果，必须保留待重试状态");
        }
        return r;
    }

    /** 启动时把活动中的券库存灌进 Redis。用 setIfAbsent：已有的 key 不动，不覆盖正在跑的库存 */
    @EventListener(ApplicationReadyEvent.class)
    public void warmUp() {
        List<SeckillVoucher> vouchers = seckillVoucherService.list();
        LocalDateTime now = LocalDateTime.now();
        int written = 0;

        for (SeckillVoucher v : vouchers) {
            if (v.getEndTime() == null || v.getEndTime().isBefore(now)) {
                continue;
            }
            if (v.getStock() == null || v.getStock() <= 0) {
                continue;
            }
            long ttl = Duration.between(now, v.getEndTime()).getSeconds() + 3600L;
            Boolean ok = stringRedisTemplate.opsForValue().setIfAbsent(
                    RedisConstants.seckillStockKey(v.getVoucherId()),
                    String.valueOf(v.getStock()),
                    ttl, TimeUnit.SECONDS);
            if (Boolean.TRUE.equals(ok)) {
                written++;
                // 逐张打 INFO 的话 1000 张券就是 1000 行，明细降到 DEBUG
                if (log.isDebugEnabled()) {
                    log.debug("库存预热 voucherId={} stock={} ttl={}s", v.getVoucherId(), v.getStock(), ttl);
                }
            }
        }
        log.info("秒杀库存预热完成：活动 {} 个，新写入 {} 个（已存在的 key 不动）", vouchers.size(), written);
    }
}
