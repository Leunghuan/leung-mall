package com.leung.service.impl;

import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.leung.dto.Result;
import com.leung.dto.OrderSnapshotDTO;
import com.leung.config.BusinessException;
import com.leung.entity.Voucher;
import com.leung.mapper.VoucherMapper;
import com.leung.mapper.ShopMapper;
import com.leung.entity.Shop;
import com.leung.entity.SeckillVoucher;
import com.leung.service.ISeckillVoucherService;
import com.leung.service.IVoucherService;
import com.leung.utils.RedisConstants;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import javax.annotation.Resource;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.time.LocalDateTime;
import java.time.ZoneId;

/**
 * <p>
 *  服务实现类
 * </p>
 *
 */
@Service
public class VoucherServiceImpl extends ServiceImpl<VoucherMapper, Voucher> implements IVoucherService {

    @Resource
    private ISeckillVoucherService seckillVoucherService;
    @Resource
    private StringRedisTemplate stringRedisTemplate;
    @Resource
    private ShopMapper shops;

    @Override
    public Result queryVoucherOfShop(Long shopId) {
        // 查询优惠券信息
        List<Voucher> vouchers = getBaseMapper().queryVoucherOfShop(shopId);
        // 返回结果
        return Result.ok(vouchers);
    }

    @Override
    @Transactional
    public void addVoucher(Voucher voucher) {
        validateVoucher(voucher);
        save(voucher);
    }

    /** 商家必须给固定核销窗口；不默认套用秒杀售卖时间，避免买到无法使用的券。 */
    private void validateVoucher(Voucher voucher) {
        if (voucher.getUseBeginTime() != null) voucher.setUseBeginTime(voucher.getUseBeginTime().withNano(0));
        if (voucher.getUseEndTime() != null) voucher.setUseEndTime(voucher.getUseEndTime().withNano(0));
        OrderSnapshotDTO snapshot = new OrderSnapshotDTO();
        snapshot.setPayAmount(voucher.getPayValue()); snapshot.setVoucherValue(voucher.getActualValue());
        Shop shop = voucher.getShopId() == null ? null : shops.selectById(voucher.getShopId());
        snapshot.setShopId(voucher.getShopId()); snapshot.setShopName(shop == null ? null : shop.getName());
        snapshot.setVoucherTitle(voucher.getTitle());
        snapshot.setUseBeginTime(voucher.getUseBeginTime()); snapshot.setUseEndTime(voucher.getUseEndTime());
        String invalid = snapshot.validationError();
        if (invalid != null) throw new BusinessException(invalid);
        if (!voucher.getUseEndTime().isAfter(LocalDateTime.now(ZoneId.of("Asia/Shanghai")))) {
            throw new BusinessException("核销结束时间必须在未来");
        }
    }

    @Override
    @Transactional
    public void addSeckillVoucher(Voucher voucher) {
        validateVoucher(voucher);
        // 保存优惠券
        save(voucher);
        // 保存秒杀信息
        SeckillVoucher seckillVoucher = new SeckillVoucher();
        seckillVoucher.setVoucherId(voucher.getId());
        seckillVoucher.setStock(voucher.getStock());
        seckillVoucher.setBeginTime(voucher.getBeginTime());
        seckillVoucher.setEndTime(voucher.getEndTime());
        seckillVoucherService.save(seckillVoucher);
        //保存秒杀库存到Redis（兜底的 JVM 预扣计数，必须给 TTL，否则活动结束后这个 key 永远留在 Redis 里）
        stringRedisTemplate.opsForValue().set(RedisConstants.SECKILL_STOCK_KEY +voucher.getId(),
                voucher.getStock().toString(), RedisConstants.SECKILL_STOCK_TTL, TimeUnit.MINUTES);
    }
}
