package com.leung.service;

import com.leung.dto.mq.OrderCreatedMessage;
import com.leung.entity.OrderReservation;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;

/** 消息转换集中在一处，避免对账补发时把“当前时间”误当成首次预占时间。 */
public final class ReservationMessages {
    private ReservationMessages() { }

    public static long reservedAt(OrderCreatedMessage msg) {
        if (msg.getReservedAt() != null) {
            return msg.getReservedAt();
        }
        // 兼容旧 RedisIdWorker：它将本地墙上时间按 UTC 编码，这里必须先还原墙上时间。
        // 旧 createTime 曾被补发逻辑重置，因此不能用它延长处理期限。
        long encodedSeconds = (msg.getOrderId() >>> 32) + 1640995200L;
        return LocalDateTime.ofEpochSecond(encodedSeconds, 0, ZoneOffset.UTC)
                .atZone(ZoneId.systemDefault()).toInstant().toEpochMilli();
    }

    public static OrderCreatedMessage from(OrderReservation row) {
        return OrderCreatedMessage.builder().orderId(row.getOrderId()).userId(row.getUserId())
                .voucherId(row.getVoucherId()).reservedAt(row.getReservedAt())
                .createTime(row.getReservedAt()).build();
    }
}
