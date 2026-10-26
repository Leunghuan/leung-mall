package com.leung.order;

import com.leung.dto.mq.OrderCreatedMessage;
import com.leung.entity.OrderReservation;
import com.leung.mapper.VoucherOrderMapper;
import com.leung.mq.OrderMessageProducer;
import com.leung.service.*;
import com.leung.task.ReconcileTask;
import com.leung.task.ReservationReleaseTask;
import com.leung.utils.RedisConstants;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.data.redis.core.StringRedisTemplate;
import java.util.Collections;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ReconcileTaskTest {
    @Test void persistentScanStillReplaysAfterLedgerLossAndRetriesFailedPublication() throws Exception {
        try (StageTwoDatabase db = new StageTwoDatabase()) {
            OrderCreatedMessage msg = OrderCreatedMessage.builder().orderId(101L).userId(1L).voucherId(1L)
                    .reservedAt(db.clock.millis()).build();
            db.service.register(msg);
            db.clock.advance(120000);
            OrderMessageProducer producer = mock(OrderMessageProducer.class);
            doThrow(new IllegalStateException("Kafka 故障")).doNothing().when(producer).sendCreatedConfirmed(any());
            ISeckillVoucherService vouchers = mock(ISeckillVoucherService.class);
            when(vouchers.list(any())).thenReturn(Collections.emptyList());
            RedissonClient redisson = mock(RedissonClient.class);
            RLock lock = mock(RLock.class);
            when(redisson.getLock(RedisConstants.LOCK_RECONCILE_KEY)).thenReturn(lock);
            when(lock.tryLock()).thenReturn(true);
            when(lock.isHeldByCurrentThread()).thenReturn(true);
            ReconcileTask task = new ReconcileTask(mock(StringRedisTemplate.class), vouchers, db.orders,
                    mock(RedisReservationStore.class), db.service, producer, mock(ReservationReleaseTask.class),
                    redisson, db.properties, new SimpleMeterRegistry(), db.clock);
            task.reconcile();
            assertEquals(OrderReservation.PENDING, db.reservations.selectById(101L).getState());
            db.clock.advance(30000);
            task.reconcile();
            verify(producer, times(2)).sendCreatedConfirmed(argThat(replay ->
                    replay.getOrderId().equals(msg.getOrderId()) && replay.getReservedAt().equals(msg.getReservedAt())));
            db.clock.advance(450000);
            task.reconcile();
            assertEquals(OrderReservation.REJECTED, db.reservations.selectById(101L).getState());
            verify(producer, times(2)).sendCreatedConfirmed(any());
        }
    }
}
