package com.leung.controller;


import com.leung.dto.Result;
import com.leung.service.IVoucherOrderService;
import com.leung.utils.Params;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import javax.annotation.Resource;

/**
 * <p>
 *  前端控制器
 * </p>
 *
 */
@RestController
@RequestMapping("/voucher-order")
public class VoucherOrderController {
    @Resource
    private IVoucherOrderService voucherOrderService;
    @PostMapping("seckill/{id}")
    public Result seckillVoucher(@PathVariable("id") Long voucherId) {
        // 非法入参不进业务层，避免拿 0/负数去查库、拼 Redis key
        return voucherOrderService.seckillVoucher(Params.positive(voucherId, "券 id"));
    }
}
