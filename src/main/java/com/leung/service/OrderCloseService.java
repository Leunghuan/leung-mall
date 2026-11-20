package com.leung.service;

import cn.hutool.json.JSONUtil;
import com.leung.constant.OrderStatus;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.leung.dto.OrderCloseResult;
import com.leung.dto.mq.RedisStockReleaseMessage;
import com.leung.entity.OrderOutbox;
import com.leung.entity.SeckillVoucher;
import com.leung.entity.VoucherOrder;
import com.leung.mapper.OrderOutboxMapper;
import com.leung.mapper.SeckillVoucherMapper;
import com.leung.mapper.VoucherOrderMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;

/**
 * RocketMQ到期检查与兜底扫描共用的关单事务；只传订单号，不兼容旧Kafka取消消息。
 * 仅操作MySQL：取消、数据库库存归还、Redis归还待办必须一起提交或一起回滚。
 * 不在事务中调用Redis/MQ；登记归还待办不代表Redis已经归还。
 */
@Service
@RequiredArgsConstructor
public class OrderCloseService {
    private final VoucherOrderMapper orders;
    private final SeckillVoucherMapper stocks;
    private final OrderOutboxMapper outbox;

    @Transactional(rollbackFor = Exception.class)
    public OrderCloseResult closeExpiredOrder(Long orderId) {
        if (orderId == null || orderId <= 0) throw new IllegalArgumentException("订单号必须为正数");
        // 行锁持有到整个事务提交，重复关单者只能在提交后读到已取消状态。
        // 这里只收订单号：库存归属和用户身份始终以数据库订单为准。
        VoucherOrder order = orders.lockForUpdate(orderId);
        if (order == null) return OrderCloseResult.NOT_FOUND;
        OrderStatus status = OrderStatus.fromCode(order.getStatus());
        if (status == OrderStatus.CANCELED) return OrderCloseResult.ALREADY_CLOSED;
        if (status != OrderStatus.UNPAID) return OrderCloseResult.NOT_UNPAID;
        status.requireTransitionTo(OrderStatus.CANCELED);
        if (order.getExpireAt() == null) {
            // 扩展期旧写入方可能留空，不能猜一个期限直接关单，也不能查询时重新续十五分钟。
            throw new IllegalStateException("订单缺少固定截止时间，需核查迁移：" + orderId);
        }
        if (order.getVoucherId() == null || order.getVoucherId() <= 0
                || order.getUserId() == null || order.getUserId() <= 0) {
            throw new IllegalStateException("订单用户或券关联无效：" + orderId);
        }
        // 不在Java里比较expireAt和now。SQL使用数据库时钟，等于截止时间也允许取消。
        if (orders.closeExpired(orderId) == 0) return OrderCloseResult.NOT_EXPIRED;

        int returned = stocks.update(null, Wrappers.<SeckillVoucher>lambdaUpdate()
                .setSql("stock = stock + 1").eq(SeckillVoucher::getVoucherId, order.getVoucherId()));
        if (returned != 1) {
            // 缺少库存记录不能伪装成成功，否则订单已取消但库存事实不完整。
            throw new IllegalStateException("订单关联库存记录缺失，取消事务已终止：" + orderId);
        }

        // 读回SQL写入的数据库时间，事件沿用同一取消时刻，不混入本机Clock/时区。
        VoucherOrder closed = orders.selectById(orderId);
        saveStockReleaseEvent(closed);
        // 不删除原订单或用户购买台账，继续保留一用户一券最多购买一次的业务约束。
        return OrderCloseResult.CLOSED;
    }

    /** 普通Mapper写入加入外层关单事务；异常必须向外抛出，不能忽略唯一键冲突。 */
    private void saveStockReleaseEvent(VoucherOrder order) {
        LocalDateTime cancelledAt = order.getCancelTime();
        String eventId = OrderOutbox.REDIS_STOCK_RELEASE + ":" + order.getId();
        RedisStockReleaseMessage message = new RedisStockReleaseMessage(eventId,
                String.valueOf(order.getId()), String.valueOf(order.getUserId()), String.valueOf(order.getVoucherId()));
        OrderOutbox event = new OrderOutbox();
        event.setEventId(eventId);
        event.setEventType(OrderOutbox.REDIS_STOCK_RELEASE);
        event.setOrderId(order.getId());
        event.setPayload(JSONUtil.toJsonStr(message));
        event.setStatus(OrderOutbox.PENDING);
        event.setAttempts(0);
        event.setNextRetryAt(cancelledAt);
        event.setCreateTime(cancelledAt);
        event.setUpdateTime(cancelledAt);
        // 库存归还不需要RocketMQ定时，deliverAt为空；现有投递器只领取ORDER_TIMEOUT_CHECK。
        outbox.insert(event);
    }
}
