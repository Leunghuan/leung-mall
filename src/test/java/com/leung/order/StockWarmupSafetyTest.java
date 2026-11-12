package com.leung.order;

import com.leung.entity.SeckillVoucher;
import com.leung.mapper.OrderReservationMapper;
import com.leung.mapper.VoucherOrderMapper;
import com.leung.service.ISeckillVoucherService;
import com.leung.service.SeckillStockService;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.test.util.ReflectionTestUtils;
import java.time.LocalDateTime;
import java.util.Collections;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class StockWarmupSafetyTest {
    @Test void missingActiveStockWithOrdersCannotBeRebuiltFromAlreadyReturnedDatabaseStock() {
        check(true);
    }
    @Test void unusedActivityCanStillWarmUpNormally() {
        check(false);
    }

    @SuppressWarnings("unchecked")
    private void check(boolean existingOrder) {
        SeckillStockService service = new SeckillStockService();
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        ValueOperations<String, String> values = mock(ValueOperations.class);
        ISeckillVoucherService vouchers = mock(ISeckillVoucherService.class);
        VoucherOrderMapper orders = mock(VoucherOrderMapper.class);
        OrderReservationMapper reservations = mock(OrderReservationMapper.class);
        when(redis.hasKey(anyString())).thenReturn(false);
        when(redis.opsForValue()).thenReturn(values);
        when(orders.selectCount(any())).thenReturn(existingOrder ? 1 : 0);
        when(reservations.selectCount(any())).thenReturn(0);
        when(vouchers.list()).thenReturn(Collections.singletonList(new SeckillVoucher().setVoucherId(1L)
                .setStock(10).setEndTime(LocalDateTime.now().plusHours(1))));
        ReflectionTestUtils.setField(service, "stringRedisTemplate", redis);
        ReflectionTestUtils.setField(service, "seckillVoucherService", vouchers);
        ReflectionTestUtils.setField(service, "orders", orders);
        ReflectionTestUtils.setField(service, "reservations", reservations);
        service.warmUp();
        if (existingOrder) verifyNoInteractions(values);
        else verify(values).setIfAbsent(eq("seckill:stock:1"), eq("10"), anyLong(), any());
    }
}
