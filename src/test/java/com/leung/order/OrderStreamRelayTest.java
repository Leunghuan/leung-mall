package com.leung.order;

import com.leung.config.OrderPipelineProperties;
import com.leung.dto.mq.OrderCreatedMessage;
import com.leung.entity.OrderReservation;
import com.leung.mq.OrderMessageProducer;
import com.leung.mq.OrderStreamRelay;
import com.leung.mq.OrderStreamStore;
import com.leung.service.OrderReservationService;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.springframework.data.redis.connection.stream.*;

import java.time.Duration;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class OrderStreamRelayTest {
    final OrderStreamStore stream = mock(OrderStreamStore.class);
    final OrderReservationService reservations = mock(OrderReservationService.class);
    final OrderMessageProducer producer = mock(OrderMessageProducer.class);
    final OrderPipelineProperties properties = new OrderPipelineProperties();
    final StageTwoDatabase.MutableClock clock = new StageTwoDatabase.MutableClock(System.currentTimeMillis());

    private MapRecord<String, String, String> event() {
        Map<String, String> fields = new HashMap<>();
        fields.put("orderId", "101"); fields.put("userId", "1"); fields.put("voucherId", "1");
        fields.put("reservedAt", String.valueOf(clock.millis()));
        return MapRecord.create(properties.getStreamKey(), fields).withId(RecordId.of(clock.millis(), 0));
    }

    private OrderStreamRelay relay() {
        return new OrderStreamRelay(stream, reservations, producer, properties, new SimpleMeterRegistry(), clock);
    }

    private OrderReservation state(String status) {
        OrderReservation row = new OrderReservation(); row.setState(status); return row;
    }

    private void emptyPending() {
        when(stream.pending(anyString(), anyInt())).thenReturn(new PendingMessages(properties.getStreamGroup(), Collections.emptyList()));
    }

    @Test void kafkaConfirmationPrecedesStreamAcknowledgment() {
        MapRecord<String, String, String> event = event();
        emptyPending();
        when(stream.read(anyString(), anyInt())).thenReturn(Collections.singletonList(event));
        when(reservations.register(any())).thenReturn(state(OrderReservation.PENDING));
        relay().relayOnce();
        InOrder ordering = inOrder(reservations, producer, stream);
        ordering.verify(reservations).register(any());
        ordering.verify(producer).sendCreatedConfirmed(any());
        ordering.verify(stream).acknowledge(event.getId());
    }

    @Test void failedSendIsNotAcknowledgedAndNewProcessClaimsIt() {
        MapRecord<String, String, String> event = event();
        emptyPending();
        when(stream.read(anyString(), anyInt())).thenReturn(Collections.singletonList(event));
        when(reservations.register(any())).thenReturn(state(OrderReservation.PENDING));
        doThrow(new IllegalStateException("Kafka 不可用")).doNothing().when(producer).sendCreatedConfirmed(any());
        relay().relayOnce();
        verify(stream, never()).acknowledge(any());
        clock.advance(60000);
        PendingMessage pending = new PendingMessage(event.getId(), Consumer.from(properties.getStreamGroup(), "old-process"),
                Duration.ofSeconds(60), 1);
        when(stream.pending(anyString(), anyInt())).thenReturn(
                new PendingMessages(properties.getStreamGroup(), Collections.singletonList(pending)));
        when(stream.claim(anyString(), eq(event.getId()), anyLong())).thenReturn(Collections.singletonList(event));
        when(stream.read(anyString(), anyInt())).thenReturn(Collections.emptyList());
        // 新实例不依赖旧进程的内存，能从消费组 PEL 认领未完成事件。
        relay().relayOnce();
        verify(producer, times(2)).sendCreatedConfirmed(any());
        verify(stream).acknowledge(event.getId());
    }

    @Test void crashAfterKafkaConfirmationBeforeAckMayResendSameOrderId() {
        MapRecord<String, String, String> event = event();
        emptyPending();
        when(stream.read(anyString(), anyInt())).thenReturn(Collections.singletonList(event));
        when(reservations.register(any())).thenReturn(state(OrderReservation.PENDING));
        doThrow(new IllegalStateException("确认前退出")).doNothing().when(stream).acknowledge(event.getId());
        relay().relayOnce();
        relay().relayOnce();
        verify(producer, times(2)).sendCreatedConfirmed(argThat(msg -> Long.valueOf(101).equals(msg.getOrderId())));
    }

    @Test void terminalRejectionFinishesRelayWithoutRecreatingOrder() {
        MapRecord<String, String, String> event = event();
        emptyPending();
        when(stream.read(anyString(), anyInt())).thenReturn(Collections.singletonList(event));
        when(reservations.register(any())).thenReturn(state(OrderReservation.REJECTED));
        relay().relayOnce();
        verifyNoInteractions(producer);
        verify(stream).acknowledge(event.getId());
    }
}
