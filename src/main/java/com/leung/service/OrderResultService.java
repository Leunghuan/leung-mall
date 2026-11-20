package com.leung.service;

import com.leung.dto.OrderResultDTO;
import com.leung.constant.OrderStatus;
import com.leung.dto.mq.OrderCreatedMessage;
import com.leung.entity.OrderReservation;
import com.leung.entity.VoucherOrder;
import com.leung.mapper.OrderReservationMapper;
import com.leung.mapper.VoucherOrderMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

/** 查询是只读操作；绝不因为用户轮询结果而重置超时或创建订单。 */
@Service
@RequiredArgsConstructor
public class OrderResultService {
    private final OrderReservationMapper reservations;
    private final VoucherOrderMapper orders;
    private final RedisReservationStore redis;

    public OrderResultDTO find(Long orderId, Long currentUserId) {
        OrderReservation row = reservations.selectById(orderId);
        VoucherOrder order = orders.selectById(orderId);
        OrderResultDTO result = new OrderResultDTO();
        result.setOrderId(orderId);
        if (row != null) {
            owner(row.getUserId(), currentUserId);
            result.setProcessingStatus(row.getState());
            result.setReservedAt(row.getReservedAt());
            result.setFailureReason(row.getRejectReason());
            result.setReleaseStatus(row.getReleaseStatus());
        } else if (order == null) {
            // Lua 已受理而转投线程尚未登记 MySQL 时，使用按订单保存的 Redis 元数据。
            OrderCreatedMessage accepted = redis.find(orderId);
            if (accepted == null) throw missing();
            owner(accepted.getUserId(), currentUserId);
            result.setProcessingStatus(OrderReservation.PENDING);
            result.setReservedAt(accepted.getReservedAt());
        }
        if (order != null) {
            owner(order.getUserId(), currentUserId);
            result.setProcessingStatus(OrderReservation.CREATED);
            result.setOrderStatus(order.getStatus());
            result.setOrderStatusName(OrderStatus.fromCode(order.getStatus()).getDescription());
            result.setSnapshotComplete(order.hasCompleteSnapshot());
            result.setSnapshotVersion(order.getSnapshotVersion());
            result.setPayAmount(order.getPayAmount()); result.setVoucherValue(order.getVoucherValue());
            result.setShopId(order.getShopId()); result.setShopName(order.getShopName());
            result.setVoucherTitle(order.getVoucherTitle());
            result.setUseBeginTime(order.getUseBeginTime()); result.setUseEndTime(order.getUseEndTime());
            result.setCreatedAt(order.getCreateTime());
            result.setPayTime(order.getPayTime());
            result.setExpireAt(order.getExpireAt());
        }
        return result;
    }

    private void owner(Long ownerId, Long currentUserId) {
        // 不对其他用户暴露该订单是否存在，统一返回 404。
        if (!ownerId.equals(currentUserId)) throw missing();
    }

    private ResponseStatusException missing() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, "订单不存在");
    }
}
