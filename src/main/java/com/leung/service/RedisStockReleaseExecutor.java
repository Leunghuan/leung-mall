package com.leung.service;

import cn.hutool.json.JSONUtil;
import com.leung.constant.OrderStatus;
import com.leung.dto.mq.RedisStockReleaseMessage;
import com.leung.entity.OrderOutbox;
import com.leung.entity.SeckillVoucher;
import com.leung.entity.VoucherOrder;
import com.leung.mapper.SeckillVoucherMapper;
import com.leung.mapper.VoucherOrderMapper;
import com.leung.utils.RedisConstants;
import lombok.RequiredArgsConstructor;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;

import java.time.ZoneId;
import java.util.Arrays;

/** 取消和退款成功共用持久归还任务、订单号标记；事务外执行Lua且按订单只增加一次库存。 */
@Service
@RequiredArgsConstructor
public class RedisStockReleaseExecutor {
    private static final DefaultRedisScript<Long> SCRIPT = new DefaultRedisScript<>();
    static {
        SCRIPT.setLocation(new ClassPathResource("release_order_stock.lua"));
        SCRIPT.setResultType(Long.class);
    }
    private final VoucherOrderMapper orders;
    private final SeckillVoucherMapper stocks;
    private final StringRedisTemplate redis;

    /** 返回1归还、0此前已处理、2活动结束跳过；不在此处更新Outbox，便于恢复确认空窗。 */
    public long release(OrderOutbox event) {
        RedisStockReleaseMessage body;
        try { body = JSONUtil.toBean(event.getPayload(), RedisStockReleaseMessage.class); }
        catch (Exception error) { throw new IllegalArgumentException("库存归还正文不是有效JSON", error); }
        if (!OrderOutbox.REDIS_STOCK_RELEASE.equals(event.getEventType()) || event.getOrderId() == null
                || event.getOrderId() <= 0 || body == null
                || !(OrderOutbox.REDIS_STOCK_RELEASE + ":" + event.getOrderId()).equals(event.getEventId())
                || !event.getEventId().equals(body.getEventId())
                || !String.valueOf(event.getOrderId()).equals(body.getOrderId())) {
            throw new IllegalArgumentException("库存归还事件身份不一致");
        }
        VoucherOrder order = orders.selectById(event.getOrderId());
        if (order == null) throw new IllegalStateException("归还事件对应订单缺失");
        if ((!Integer.valueOf(OrderStatus.CANCELED.getCode()).equals(order.getStatus())
                && !Integer.valueOf(OrderStatus.REFUNDED.getCode()).equals(order.getStatus())) || order.getUserId() == null || order.getUserId() <= 0
                || order.getVoucherId() == null || order.getVoucherId() <= 0
                || !String.valueOf(order.getUserId()).equals(body.getUserId())
                || !String.valueOf(order.getVoucherId()).equals(body.getVoucherId())) {
            throw new IllegalArgumentException("订单未取消/未退款成功或用户/券归属不一致");
        }
        SeckillVoucher voucher = stocks.selectById(order.getVoucherId());
        if (voucher == null || voucher.getEndTime() == null) {
            throw new IllegalStateException("归还事件对应活动或结束时间缺失");
        }
        long endAt = voucher.getEndTime().atZone(ZoneId.of("Asia/Shanghai")).toInstant().toEpochMilli();
        String fingerprint = order.getId() + "|" + order.getUserId() + "|" + order.getVoucherId();
        Long result = redis.execute(SCRIPT, Arrays.asList(RedisConstants.seckillStockKey(order.getVoucherId()),
                        RedisConstants.seckillOrderKey(order.getVoucherId()), RedisConstants.stockReleaseMarkerKey(order.getId())),
                String.valueOf(order.getUserId()), String.valueOf(order.getId()), fingerprint, String.valueOf(endAt));
        if (result == null || result < 0 || result > 2) throw new IllegalStateException("Redis未返回有效的归还结果");
        return result;
    }
}
