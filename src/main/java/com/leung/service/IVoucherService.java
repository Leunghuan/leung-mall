package com.leung.service;

import com.leung.dto.Result;
import com.leung.entity.Voucher;
import com.baomidou.mybatisplus.extension.service.IService;

/**
 * <p>
 *  服务类
 * </p>
 *
 */
public interface IVoucherService extends IService<Voucher> {

    Result queryVoucherOfShop(Long shopId);
    /** 创建普通券，同样校验金额和核销有效期。 */
    void addVoucher(Voucher voucher);

    void addSeckillVoucher(Voucher voucher);
}
