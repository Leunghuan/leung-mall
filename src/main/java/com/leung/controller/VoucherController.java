package com.leung.controller;


import com.leung.dto.Result;
import com.leung.auth.AnonymousAccess;
import com.leung.auth.RequirePermission;
import com.leung.auth.AccessService;
import com.leung.entity.Voucher;
import com.leung.service.IVoucherService;
import org.springframework.web.bind.annotation.*;

import javax.annotation.Resource;

/**
 * <p>
 *  前端控制器
 * </p>
 *
 */
@RestController
@RequestMapping("/voucher")
public class VoucherController {

    @Resource
    private IVoucherService voucherService;
    @Resource
    private AccessService accessService;

    /**
     * 新增普通券
     * @param voucher 优惠券信息
     * @return 优惠券id
     */
    @PostMapping
    @RequirePermission("voucher:create")
    public Result addVoucher(@RequestBody Voucher voucher) {
        accessService.requireShop(voucher.getShopId(), "voucher:create");
        voucherService.addVoucher(voucher);
        return Result.ok(voucher.getId());
    }

    /**
     * 新增秒杀券
     * @param voucher 优惠券信息，包含秒杀信息
     * @return 优惠券id
     */
    @PostMapping("seckill")
    @RequirePermission("voucher:create")
    public Result addSeckillVoucher(@RequestBody Voucher voucher) {
        accessService.requireShop(voucher.getShopId(), "voucher:create");
        voucherService.addSeckillVoucher(voucher);
        return Result.ok(voucher.getId());
    }

    /**
     * 查询店铺的优惠券列表
     * @param shopId 店铺id
     * @return 优惠券列表
     */
    @GetMapping("/list/{shopId}")
    @AnonymousAccess
    public Result queryVoucherOfShop(@PathVariable("shopId") Long shopId) {
       return voucherService.queryVoucherOfShop(shopId);
    }
}
