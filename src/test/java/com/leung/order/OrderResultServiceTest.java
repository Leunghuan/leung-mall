package com.leung.order;

import com.leung.dto.OrderResultDTO;
import com.leung.dto.mq.OrderCreatedMessage;
import com.leung.entity.OrderReservation;
import com.leung.service.OrderResultService;
import com.leung.service.RedisReservationStore;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class OrderResultServiceTest {
    @Test void acceptedRequestCanBeQueriedBeforeDatabaseRegistration() throws Exception {
        try (StageTwoDatabase db = new StageTwoDatabase()) {
            RedisReservationStore redis = mock(RedisReservationStore.class);
            when(redis.find(101L)).thenReturn(OrderCreatedMessage.builder().orderId(101L).userId(1L)
                    .voucherId(1L).reservedAt(db.clock.millis()).build());
            OrderResultService service = new OrderResultService(db.reservations, db.orders, redis);
            assertEquals(OrderReservation.PENDING, service.find(101L, 1L).getProcessingStatus());
            assertEquals(HttpStatus.NOT_FOUND, assertThrows(ResponseStatusException.class,
                    () -> service.find(101L, 2L)).getStatus());
        }
    }

    @Test void createdAndRejectedResultsAreOwnedAndHaveDifferentMeanings() throws Exception {
        try (StageTwoDatabase db = new StageTwoDatabase()) {
            RedisReservationStore redis = mock(RedisReservationStore.class);
            OrderResultService service = new OrderResultService(db.reservations, db.orders, redis);
            OrderCreatedMessage first = OrderCreatedMessage.builder().orderId(101L).userId(1L).voucherId(1L)
                    .reservedAt(db.clock.millis()).build();
            db.service.create(first);
            OrderResultDTO created = service.find(101L, 1L);
            assertEquals(OrderReservation.CREATED, created.getProcessingStatus());
            assertEquals(Integer.valueOf(1), created.getOrderStatus());
            assertEquals(created.getCreatedAt().plusMinutes(15), created.getExpireAt());
            db.clock.advance(60000);
            assertEquals(created.getExpireAt(), service.find(101L, 1L).getExpireAt());
            OrderCreatedMessage second = OrderCreatedMessage.builder().orderId(102L).userId(1L).voucherId(1L)
                    .reservedAt(db.clock.millis()).build();
            db.service.create(second);
            assertEquals(OrderReservation.REJECTED, service.find(102L, 1L).getProcessingStatus());
            assertNotNull(service.find(102L, 1L).getFailureReason());
            assertThrows(ResponseStatusException.class, () -> service.find(101L, 2L));
            assertThrows(ResponseStatusException.class, () -> service.find(102L, 2L));
            assertThrows(ResponseStatusException.class, () -> service.find(999L, 1L));
        }
    }
}
