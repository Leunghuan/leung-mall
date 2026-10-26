package com.leung.order;

import cn.hutool.json.JSONUtil;
import com.leung.config.OrderPipelineProperties;
import com.leung.controller.AdminMqController;
import com.leung.dto.UserDTO;
import com.leung.dto.mq.OrderCreatedMessage;
import com.leung.entity.MqDeadLetter;
import com.leung.entity.OrderReservation;
import com.leung.mapper.AuthAuditMapper;
import com.leung.mapper.MqDeadLetterMapper;
import com.leung.mq.OrderMessageHandler;
import com.leung.mq.OrderMessageProducer;
import com.leung.service.IVoucherOrderService;
import com.leung.service.OrderReservationService;
import com.leung.service.ReservationMessages;
import com.leung.utils.UserHolder;
import org.junit.jupiter.api.Test;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.kafka.support.Acknowledgment;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.TimeZone;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class OrderConsumerAndReplayTest {
    private OrderCreatedMessage msg() {
        return OrderCreatedMessage.builder().orderId(101L).userId(1L).voucherId(1L)
                .reservedAt(System.currentTimeMillis()).build();
    }

    @Test void unknownDuplicateIsRetriedAndFailedRetryPublicationDoesNotAck() throws Exception {
        OrderMessageHandler handler = new OrderMessageHandler();
        IVoucherOrderService orders = mock(IVoucherOrderService.class);
        OrderMessageProducer producer = mock(OrderMessageProducer.class);
        RedissonClient redisson = mock(RedissonClient.class);
        RLock lock = mock(RLock.class);
        when(redisson.getLock(anyString())).thenReturn(lock);
        when(lock.tryLock(anyLong(), any())).thenReturn(true);
        when(lock.isHeldByCurrentThread()).thenReturn(true);
        ReflectionTestUtils.setField(handler, "voucherOrderService", orders);
        ReflectionTestUtils.setField(handler, "producer", producer);
        ReflectionTestUtils.setField(handler, "redissonClient", redisson);
        doThrow(new DuplicateKeyException("尚未识别的唯一键冲突")).when(orders).doCreateOrder(any());
        Acknowledgment first = mock(Acknowledgment.class);
        handler.handle(JSONUtil.toJsonStr(msg()), first, "order.created");
        org.mockito.InOrder sequence = inOrder(producer, first);
        sequence.verify(producer).sendRetry(any());
        sequence.verify(first).acknowledge();
        Acknowledgment second = mock(Acknowledgment.class);
        doThrow(new IllegalStateException("转重试发送失败")).when(producer).sendRetry(any());
        assertThrows(IllegalStateException.class,
                () -> handler.handle(JSONUtil.toJsonStr(msg()), second, "order.created"));
        verifyNoInteractions(second);
    }

    @Test void failedAdminReplayDoesNotMarkDeadLetterAsReplayed() {
        AdminMqController controller = new AdminMqController();
        MqDeadLetterMapper letters = mock(MqDeadLetterMapper.class);
        OrderMessageProducer producer = mock(OrderMessageProducer.class);
        OrderReservationService reservations = mock(OrderReservationService.class);
        AuthAuditMapper audits = mock(AuthAuditMapper.class);
        ReflectionTestUtils.setField(controller, "deadLetterMapper", letters);
        ReflectionTestUtils.setField(controller, "producer", producer);
        ReflectionTestUtils.setField(controller, "reservations", reservations);
        ReflectionTestUtils.setField(controller, "audits", audits);
        MqDeadLetter row = new MqDeadLetter(); row.setId(1L); row.setStatus(0); row.setPayload(JSONUtil.toJsonStr(msg()));
        when(letters.selectById(1L)).thenReturn(row);
        OrderReservation state = new OrderReservation(); state.setState(OrderReservation.PENDING);
        when(reservations.register(any())).thenReturn(state);
        doThrow(new IllegalStateException("Kafka 不可用")).when(producer).sendCreatedConfirmed(any());
        UserDTO user = new UserDTO(); user.setId(3L); UserHolder.saveUser(user);
        try {
            assertThrows(IllegalStateException.class, () -> controller.replay(1L));
            verify(letters, never()).update(any(), any());
            verify(audits).insert(argThat(audit -> audit.getDetail().contains("REPLAY_FAILED")));
            state.setState(OrderReservation.REJECTED);
            assertFalse(controller.replay(1L).getSuccess());
            verify(producer, times(1)).sendCreatedConfirmed(any());
        } finally { UserHolder.removeUser(); }
    }

    @Test void legacyIdTimeIsDecodedWithoutUsingReplayCreateTime() {
        TimeZone previous = TimeZone.getDefault();
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("Asia/Shanghai"));
            LocalDateTime local = LocalDateTime.of(2026, 10, 26, 12, 0);
            long encoded = ((local.toEpochSecond(ZoneOffset.UTC) - 1640995200L) << 32) | 1;
            OrderCreatedMessage legacy = OrderCreatedMessage.builder().orderId(encoded)
                    .createTime(System.currentTimeMillis()).build();
            assertEquals(local.toInstant(ZoneOffset.ofHours(8)).toEpochMilli(), ReservationMessages.reservedAt(legacy));
        } finally { TimeZone.setDefault(previous); }
    }

    @Test void configurationRejectsInvalidDeadlineAndUnboundedBatch() {
        OrderPipelineProperties properties = new OrderPipelineProperties();
        properties.validate();
        properties.setRejectAfterMs(properties.getRepairAfterMs());
        assertThrows(IllegalArgumentException.class, properties::validate);
        properties.setRejectAfterMs(600000); properties.setBatchSize(0);
        assertThrows(IllegalArgumentException.class, properties::validate);
    }
}
