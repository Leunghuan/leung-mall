package com.leung.order;

import com.leung.entity.Shop;
import com.leung.entity.Voucher;
import com.leung.mapper.ShopMapper;
import com.leung.service.impl.VoucherServiceImpl;
import com.leung.config.BusinessException;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import java.time.LocalDateTime;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 商家创建入口与异步建单分别校验，不能只依赖前端必填。 */
class VoucherSnapshotValidationTest {
    private Voucher voucher() {
        return new Voucher().setShopId(1L).setTitle("测试券").setPayValue(9000L).setActualValue(10000L)
                .setUseBeginTime(LocalDateTime.now().plusDays(1).withNano(900000000))
                .setUseEndTime(LocalDateTime.now().plusDays(30).withNano(900000000));
    }
    private VoucherServiceImpl service() {
        VoucherServiceImpl service = spy(new VoucherServiceImpl());
        ShopMapper shops = mock(ShopMapper.class);
        when(shops.selectById(1L)).thenReturn(new Shop().setId(1L).setName("真实店名"));
        ReflectionTestUtils.setField(service, "shops", shops);
        doReturn(true).when(service).save(any(Voucher.class));
        return service;
    }

    @Test void merchantProvidesSeparateUseWindowAndStorageUsesSecondPrecision() {
        VoucherServiceImpl service = service(); Voucher voucher = voucher();
        service.addVoucher(voucher);
        verify(service).save(voucher);
        assertEquals(0, voucher.getUseBeginTime().getNano()); assertEquals(0, voucher.getUseEndTime().getNano());
        assertNull(voucher.getBeginTime(), "普通券核销时间不写进秒杀销售时间");
    }

    @Test void malformedAmountsOrWindowNeverReachSave() {
        for (int item = 0; item < 7; item++) {
            Voucher voucher = voucher();
            if (item == 0) voucher.setPayValue(0L);
            if (item == 1) voucher.setActualValue(-1L);
            if (item == 2) voucher.setUseBeginTime(null);
            if (item == 3) voucher.setUseEndTime(voucher.getUseBeginTime());
            if (item == 4) voucher.setShopId(999L);
            if (item == 5) voucher.setTitle(" ");
            if (item == 6) { voucher.setUseBeginTime(LocalDateTime.now().minusDays(2)); voucher.setUseEndTime(LocalDateTime.now().minusDays(1)); }
            VoucherServiceImpl service = service();
            assertThrows(BusinessException.class, () -> service.addVoucher(voucher));
            verify(service, never()).save(any(Voucher.class));
        }
    }
}
