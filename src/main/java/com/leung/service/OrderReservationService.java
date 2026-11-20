package com.leung.service;

import cn.hutool.json.JSONUtil;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.leung.config.OrderPipelineProperties;
import com.leung.constant.KafkaTopics;
import com.leung.constant.OrderStatus;
import com.leung.dto.OrderSnapshotDTO;
import com.leung.dto.mq.OrderCreatedMessage;
import com.leung.dto.mq.OrderTimeoutCheckMessage;
import com.leung.entity.MqConsumeLog;
import com.leung.entity.OrderOutbox;
import com.leung.entity.OrderReservation;
import com.leung.entity.SeckillVoucher;
import com.leung.entity.VoucherOrder;
import com.leung.mapper.MqConsumeLogMapper;
import com.leung.mapper.OrderOutboxMapper;
import com.leung.mapper.OrderReservationMapper;
import com.leung.mapper.SeckillVoucherMapper;
import com.leung.mapper.VoucherOrderMapper;
import com.leung.mapper.VoucherMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;

/**
 * 所有建单/终止入口都先补建、再锁定同一个 order_id。
 * Redis 锁可以减少竞争，但数据库行锁与终态才是阻止迟到消息复活的依据。
 * 本类只操作 MySQL；事务内不等待 Kafka/RocketMQ，也不直接修改 Redis。
 */
@Service
@RequiredArgsConstructor
public class OrderReservationService {
    private final OrderReservationMapper reservations;
    private final VoucherOrderMapper orders;
    private final SeckillVoucherMapper stocks;
    private final MqConsumeLogMapper consumeLogs;
    private final OrderOutboxMapper outbox;
    private final VoucherMapper vouchers;
    private final OrderPipelineProperties properties;
    private final Clock orderClock;

    /** 转投前登记：即使 Kafka 故障，数据库也能扫描这笔 PENDING 并最终终止。 */
    @Transactional(rollbackFor = Exception.class)
    public OrderReservation register(OrderCreatedMessage msg) {
        OrderReservation row = lock(msg);
        inspect(row);
        return row;
    }

    /** 订单、数据库扣库存、到期检查事件、消费记录与 CREATED 必须在同一事务提交。 */
    @Transactional(rollbackFor = Exception.class)
    public void create(OrderCreatedMessage msg) {
        OrderReservation row = lock(msg);
        inspect(row);
        if (!OrderReservation.PENDING.equals(row.getState())) {
            return;
        }
        VoucherOrder previous = orders.selectOne(Wrappers.<VoucherOrder>lambdaQuery()
                .eq(VoucherOrder::getUserId, row.getUserId()).eq(VoucherOrder::getVoucherId, row.getVoucherId()));
        if (previous != null) {
            reject(row, "同一用户已购买此券，已有订单：" + previous.getId());
            return;
        }
        OrderSnapshotDTO snapshot = vouchers.snapshotForOrder(row.getVoucherId());
        String invalid = snapshot == null ? "优惠券已下架、不存在或关联店铺缺失" : snapshot.validationError();
        if (invalid == null && !snapshot.getUseEndTime().isAfter(LocalDateTime.now(orderClock))) invalid = "券核销有效期已结束";
        if (invalid != null) {
            // 业务配置错误是明确拒绝，沿用原有持久预占释放，不进入无意义的建单重试。
            reject(row, invalid);
            return;
        }
        int deducted = stocks.update(null, Wrappers.<SeckillVoucher>lambdaUpdate()
                .setSql("stock = stock - 1").eq(SeckillVoucher::getVoucherId, row.getVoucherId())
                .gt(SeckillVoucher::getStock, 0));
        if (deducted == 0) {
            reject(row, "数据库库存不足，无法创建订单");
            return;
        }
        // 十五分钟从订单创建时起算，不使用可能已经等待数分钟的 Redis reservedAt。
        // 同一次取时生成 createTime/expireAt；上面的终态判断使重复消息不会延长期限。
        // 现有MySQL时间列精确到秒，先统一精度，避免JSON毫秒时间与落库截止时间不一致。
        LocalDateTime createdAt = LocalDateTime.now(orderClock).withNano(0);
        if (!snapshot.getUseEndTime().isAfter(createdAt)) {
            // 等待库存行锁期间也可能跨过核销终点，同事务撤销刚才的扣减，再明确拒绝预占。
            int restored = stocks.update(null, Wrappers.<SeckillVoucher>lambdaUpdate()
                    .setSql("stock = stock + 1").eq(SeckillVoucher::getVoucherId, row.getVoucherId()));
            if (restored != 1) throw new IllegalStateException("拒绝过期券时库存恢复失败");
            reject(row, "等待库存期间券核销有效期已结束");
            return;
        }
        VoucherOrder order = new VoucherOrder().setId(row.getOrderId()).setUserId(row.getUserId())
                .setVoucherId(row.getVoucherId()).setStatus(OrderStatus.UNPAID.getCode())
                .setSnapshotVersion(1).setPayAmount(snapshot.getPayAmount()).setVoucherValue(snapshot.getVoucherValue())
                .setShopId(snapshot.getShopId()).setShopName(snapshot.getShopName()).setVoucherTitle(snapshot.getVoucherTitle())
                .setUseBeginTime(snapshot.getUseBeginTime()).setUseEndTime(snapshot.getUseEndTime())
                .setCreateTime(createdAt).setExpireAt(createdAt.plusMinutes(15)).setUpdateTime(createdAt);
        orders.insert(order);
        // 普通Mapper INSERT加入当前Spring事务。只登记待办，不在事务中调用消息中间件。
        // 插入异常必须向外抛出：不能吞异常或用INSERT IGNORE，让订单在缺少事件时提交。
        saveTimeoutCheckEvent(order);
        consumeLogs.insert(new MqConsumeLog().setMsgId(String.valueOf(row.getOrderId()))
                .setTopic(KafkaTopics.ORDER_CREATED));
        row.setState(OrderReservation.CREATED);
        reservations.updateById(row);
    }

    /** 只由上面的建单事务调用，不开启独立事务；任一后续步骤失败，事件也必须一起回滚。 */
    private void saveTimeoutCheckEvent(VoucherOrder order) {
        String eventId = OrderOutbox.ORDER_TIMEOUT_CHECK + ":" + order.getId();
        // 数据库DATETIME按项目约定保存上海时间，转Unix毫秒时必须显式指定同一个时区。
        long expireAtMillis = order.getExpireAt().atZone(ZoneId.of("Asia/Shanghai")).toInstant().toEpochMilli();
        OrderTimeoutCheckMessage message = new OrderTimeoutCheckMessage(
                eventId, String.valueOf(order.getId()), expireAtMillis);
        OrderOutbox event = new OrderOutbox();
        event.setEventId(eventId);
        event.setEventType(OrderOutbox.ORDER_TIMEOUT_CHECK);
        event.setOrderId(order.getId());
        event.setPayload(JSONUtil.toJsonStr(message));
        event.setDeliverAt(order.getExpireAt());
        event.setStatus(OrderOutbox.PENDING);
        event.setAttempts(0);
        // 允许后续投递器尽早发送，让RocketMQ等待deliverAt；此处不能把领取时间设为到期时间。
        event.setNextRetryAt(order.getCreateTime());
        event.setCreateTime(order.getCreateTime());
        event.setUpdateTime(order.getCreateTime());
        // id由MySQL自增；初始租约、错误、完成时间为空，之后由投递器领取。
        outbox.insert(event);
    }

    /**
     * 唯一键冲突发生后，原建单事务已经回滚，调用方才可进入这里的新事务。
     * 只根据真实订单分类；未知的唯一键冲突继续抛出，不能一律 ACK 为成功。
     */
    @Transactional(rollbackFor = Exception.class)
    public boolean resolveDuplicate(OrderCreatedMessage msg) {
        OrderReservation row = lock(msg);
        inspect(row);
        if (!OrderReservation.PENDING.equals(row.getState())) {
            return true;
        }
        VoucherOrder previous = orders.selectOne(Wrappers.<VoucherOrder>lambdaQuery()
                .eq(VoucherOrder::getUserId, row.getUserId()).eq(VoucherOrder::getVoucherId, row.getVoucherId()));
        if (previous == null) {
            return false;
        }
        reject(row, "同一用户已购买此券，已有订单：" + previous.getId());
        return true;
    }

    /** 对账保留补发分支。领取补发机会后先提交事务，再在事务外同步发送。 */
    @Transactional(rollbackFor = Exception.class)
    public OrderCreatedMessage claimReplay(OrderCreatedMessage msg) {
        OrderReservation row = lock(msg);
        inspect(row);
        long now = orderClock.millis();
        if (!OrderReservation.PENDING.equals(row.getState()) || now < row.getNextRepairAt()
                || now - row.getReservedAt() < properties.getRepairAfterMs()) {
            return null;
        }
        row.setNextRepairAt(now + properties.getRepairIntervalMs());
        reservations.updateById(row);
        // reservedAt 沿用数据库首次时间，不能因对账补发而延长十分钟期限。
        return ReservationMessages.from(row);
    }

    public List<OrderReservation> pendingAfter(long cursor, int size) {
        return reservations.selectList(Wrappers.<OrderReservation>lambdaQuery()
                .eq(OrderReservation::getState, OrderReservation.PENDING)
                .le(OrderReservation::getNextRepairAt, orderClock.millis())
                .gt(OrderReservation::getOrderId, cursor).orderByAsc(OrderReservation::getOrderId)
                .last("LIMIT " + size));
    }

    public List<OrderReservation> releasesAfter(long cursor, int size) {
        return reservations.selectList(Wrappers.<OrderReservation>lambdaQuery()
                .eq(OrderReservation::getReleaseStatus, OrderReservation.RELEASE_PENDING)
                .le(OrderReservation::getReleaseRetryAt, orderClock.millis())
                .gt(OrderReservation::getOrderId, cursor).orderByAsc(OrderReservation::getOrderId)
                .last("LIMIT " + size));
    }

    public void released(Long id) {
        reservations.update(null, Wrappers.<OrderReservation>lambdaUpdate()
                .set(OrderReservation::getReleaseStatus, OrderReservation.RELEASE_DONE)
                .set(OrderReservation::getLastError, null)
                .eq(OrderReservation::getOrderId, id)
                .eq(OrderReservation::getReleaseStatus, OrderReservation.RELEASE_PENDING));
    }

    public void releaseFailed(OrderReservation row, Exception failure) {
        int attempts = row.getReleaseAttempts() + 1;
        long delay = Math.min(properties.getRetryMaxMs(), 1000L << Math.min(attempts, 16));
        String error = failure.toString();
        reservations.update(null, Wrappers.<OrderReservation>lambdaUpdate()
                .set(OrderReservation::getReleaseAttempts, attempts)
                .set(OrderReservation::getReleaseRetryAt, orderClock.millis() + delay)
                .set(OrderReservation::getLastError, error.substring(0, Math.min(255, error.length())))
                .eq(OrderReservation::getOrderId, row.getOrderId())
                .eq(OrderReservation::getReleaseStatus, OrderReservation.RELEASE_PENDING));
    }

    private OrderReservation lock(OrderCreatedMessage msg) {
        if (msg == null || msg.getOrderId() == null || msg.getOrderId() <= 0
                || msg.getUserId() == null || msg.getUserId() <= 0
                || msg.getVoucherId() == null || msg.getVoucherId() <= 0) {
            throw new IllegalArgumentException("预占消息缺少有效的订单、用户或券编号");
        }
        long reservedAt = ReservationMessages.reservedAt(msg);
        if (reservedAt <= 0 || reservedAt > orderClock.millis() + 30000) {
            throw new IllegalArgumentException("预占时间无效，请检查应用与 Redis 的时钟");
        }
        reservations.ensure(msg.getOrderId(), msg.getUserId(), msg.getVoucherId(), reservedAt,
                reservedAt + properties.getRepairAfterMs());
        OrderReservation row = reservations.lock(msg.getOrderId());
        if (!row.getUserId().equals(msg.getUserId()) || !row.getVoucherId().equals(msg.getVoucherId())) {
            throw new IllegalArgumentException("同一订单号的用户或券信息不一致");
        }
        return row;
    }

    /** 调用者已持有预占行锁，创建与终止不能越过彼此。 */
    private void inspect(OrderReservation row) {
        if (OrderReservation.REJECTED.equals(row.getState())) {
            return;
        }
        VoucherOrder actual = orders.selectById(row.getOrderId());
        if (actual != null) {
            if (!actual.getUserId().equals(row.getUserId()) || !actual.getVoucherId().equals(row.getVoucherId())) {
                throw new IllegalStateException("订单与预占归属不一致：" + row.getOrderId());
            }
            // 兼容升级前已经存在的订单；也使对账按数据库事实结束，不再回滚已建订单。
            if (!OrderReservation.CREATED.equals(row.getState())) {
                row.setState(OrderReservation.CREATED);
                reservations.updateById(row);
            }
        } else if (OrderReservation.CREATED.equals(row.getState())) {
            throw new IllegalStateException("CREATED 对应订单缺失，需要人工核查：" + row.getOrderId());
        } else if (orderClock.millis() - row.getReservedAt() >= properties.getRejectAfterMs()) {
            reject(row, "预占超过建单期限，已终止请求");
        }
    }

    private void reject(OrderReservation row, String reason) {
        row.setState(OrderReservation.REJECTED);
        row.setRejectReason(reason);
        row.setReleaseStatus(OrderReservation.RELEASE_PENDING);
        row.setReleaseRetryAt(orderClock.millis());
        reservations.updateById(row);
    }
}
